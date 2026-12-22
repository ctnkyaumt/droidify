package com.looker.droidify.network

import com.looker.droidify.network.header.inRange
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection.HTTP_BAD_METHOD
import java.net.HttpURLConnection.HTTP_NOT_IMPLEMENTED
import java.net.HttpURLConnection.HTTP_NOT_MODIFIED
import java.net.HttpURLConnection.HTTP_OK
import java.net.HttpURLConnection.HTTP_PARTIAL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Date
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response

/**
 * Downloads large files in parallel HTTP/1.1 byte-range segments, each on its own TCP connection.
 *
 * Correctness guarantees:
 * - Probes with `HEAD` (falling back to `GET Range: bytes=0-0` if `HEAD` lacks range/length info
 *   or is unsupported) to obtain total length, `Accept-Ranges: bytes`, and a strong `ETag` or
 *   `Last-Modified` validator.
 * - Sends `If-Range: <validator>` on every segment request. A `200`, `416`, or mismatched
 *   `Content-Range` aborts segmented downloading and returns [Outcome.NotSegmentable] so the
 *   caller falls back to a full single-stream download.
 * - Persists segment progress in `<target>.segments` so interrupted downloads resume across restarts
 *   when URL, total size, and validator still match, and deletes the sidecar on completion or
 *   [Outcome.NotSegmentable].
 * - Splits the slowest active segment in half (work-stealing) when a worker finishes early and
 *   enough bytes remain, preventing a single slow connection from stalling completion.
 */
internal class SegmentedDownloader(
    private val client: OkHttpClient,
    private val dispatcher: CoroutineDispatcher,
    private val retryPolicy: DownloadRetryPolicy = DownloadRetryPolicy(),
    private val minSegmentBytes: Long = DEFAULT_MIN_SEGMENT_BYTES,
    private val maxSegments: Int = DEFAULT_MAX_SEGMENTS,
) {
    init {
        require(minSegmentBytes > 0L) { "minSegmentBytes must be positive" }
        require(maxSegments >= 1) { "maxSegments must be at least 1" }
    }

    private val minPartBytes: Long = (minSegmentBytes / maxSegments).coerceAtLeast(1L)
    private val minSplitBytes: Long = (minPartBytes / 2).coerceAtLeast(1L)

    // HTTP/1.1 forces a separate TCP connection per concurrent segment while inheriting
    // proxy selector, timeouts, and interceptors from the base client.
    private val http1Client: OkHttpClient by lazy {
        client.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
    }

    sealed interface Outcome {
        /** Completed segmented download or terminal error response. */
        data class Finished(val response: NetworkResponse) : Outcome

        /** Not eligible for segmentation or the remote file changed; caller should download whole. */
        data object NotSegmentable : Outcome
    }

    suspend fun download(
        url: String,
        target: File,
        headers: Headers.Builder.() -> Unit = {},
        block: ProgressListener? = null,
    ): Outcome = withContext(dispatcher) {
        val requestHeaders = Headers.Builder().apply(headers).build()
        val probe = retryWhileTransient(
            retryable = { result, attempt ->
                result is Probe.Failed && retryPolicy.shouldRetry(result.error, attempt)
            },
        ) {
            probe(url, requestHeaders)
        }
        when (probe) {
            is Probe.Direct -> Outcome.Finished(probe.response)

            is Probe.Failed -> Outcome.Finished(probe.error)

            is Probe.NotSegmentable -> {
                discard(target)
                Outcome.NotSegmentable
            }

            is Probe.Segmentable -> {
                if (probe.total < minSegmentBytes) {
                    discard(target)
                    Outcome.NotSegmentable
                } else {
                    downloadInParts(url, target, requestHeaders, block, probe)
                }
            }
        }
    }

    private fun discard(target: File) {
        val state = stateFile(target)
        if (state.exists()) {
            target.delete()
            state.delete()
        }
    }

    private suspend fun downloadInParts(
        url: String,
        target: File,
        requestHeaders: Headers,
        block: ProgressListener?,
        probe: Probe.Segmentable,
    ): Outcome {
        val parts = resumedParts(url, target, probe) ?: try {
            freshParts(target, probe.total)
        } catch (e: IOException) {
            return Outcome.Finished(e.asNetworkError())
        }
        val lastReported = AtomicLong(-1L)
        var shouldSaveState = true
        val result = try {
            RandomAccessFile(target, "rw").use { file ->
                try {
                    coroutineScope {
                        val connections = List(minOf(parts.size, maxSegments)) {
                            launch {
                                runParts(url, requestHeaders, probe, parts, file.channel)
                            }
                        }
                        val reporter = launch {
                            while (isActive) {
                                val current = parts.received()
                                reportProgress(current, probe.total, lastReported, block)
                                saveState(target, url, probe, parts)
                                if (current == probe.total && connections.any { it.isActive }) {
                                    connections.forEach { it.cancel() }
                                }
                                delay(REPORT_INTERVAL_MS)
                            }
                        }
                        connections.joinAll()
                        reporter.cancelAndJoin()
                    }
                    val finalBytes = parts.received()
                    reportProgress(finalBytes, probe.total, lastReported, block)
                    shouldSaveState = false
                    if (finalBytes == probe.total) {
                        Outcome.Finished(NetworkResponse.Success(HTTP_OK, probe.lastModified, probe.etag))
                    } else {
                        Outcome.NotSegmentable
                    }
                } catch (e: PartFailed) {
                    Outcome.Finished(e.error)
                } catch (e: FileChanged) {
                    shouldSaveState = false
                    Outcome.NotSegmentable
                } finally {
                    withContext(NonCancellable) {
                        if (shouldSaveState) {
                            saveState(target, url, probe, parts)
                        }
                    }
                }
            }
        } catch (e: IOException) {
            Outcome.Finished(e.asNetworkError())
        }
        when (result) {
            is Outcome.Finished -> if (result.response is NetworkResponse.Success) {
                stateFile(target).delete()
            }

            Outcome.NotSegmentable -> {
                target.delete()
                stateFile(target).delete()
            }
        }
        return result
    }

    private suspend fun runParts(
        url: String,
        requestHeaders: Headers,
        probe: Probe.Segmentable,
        parts: Parts,
        channel: FileChannel,
    ) {
        while (true) {
            val part = parts.claim() ?: return
            val outcome = retryWhileTransient(
                retryable = { result, attempt ->
                    result is NetworkResponse.Error && retryPolicy.shouldRetry(result, attempt)
                },
            ) {
                fetchPart(url, requestHeaders, probe, part, parts, channel)
            }
            if (outcome is NetworkResponse.Error) throw PartFailed(outcome)
        }
    }

    private suspend fun fetchPart(
        url: String,
        requestHeaders: Headers,
        probe: Probe.Segmentable,
        part: Part,
        parts: Parts,
        channel: FileChannel,
    ): NetworkResponse = try {
        val (from, to) = parts.remainingRange(part)
            ?: return NetworkResponse.Success(HTTP_PARTIAL, null, null)
        val request = buildRequest(url, requestHeaders) {
            removeAll("Range")
            inRange(from, to)
            set("If-Range", probe.validator)
        }
        val job = currentCoroutineContext()[Job]
        http1Client.executeCancellable(request) { response ->
            when (response.code) {
                HTTP_PARTIAL -> {
                    val contentRange = parseContentRange(response)
                    if (
                        contentRange == null ||
                        contentRange.start != from ||
                        contentRange.end < from ||
                        contentRange.total != probe.total
                    ) {
                        throw FileChanged("Server returned unexpected Content-Range")
                    }
                    writePart(response, part, parts, channel, job)
                }

                HTTP_OK -> throw FileChanged("Remote file changed (server returned 200 to If-Range)")
                HTTP_RANGE_NOT_SATISFIABLE -> throw FileChanged("Requested range outside remote file")
                else -> NetworkResponse.Error.Http(response.code)
            }
        }
    } catch (e: FileChanged) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        e.asNetworkError()
    }

    private fun writePart(
        response: Response,
        part: Part,
        parts: Parts,
        channel: FileChannel,
        job: Job?,
    ): NetworkResponse {
        val stream = response.body.byteStream()
        val buffer = ByteArray(BUFFER_SIZE)
        while (job?.isActive != false) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            val slice = parts.beginWrite(part, read.toLong())
                ?: return NetworkResponse.Success(HTTP_PARTIAL, null, null)
            var written = 0
            try {
                while (written < slice.length) {
                    written += channel.write(
                        ByteBuffer.wrap(buffer, written, slice.length - written),
                        slice.position + written,
                    )
                }
            } finally {
                parts.finishWrite(part, written.toLong())
            }
            if (parts.remaining(part) == 0L) {
                return NetworkResponse.Success(HTTP_PARTIAL, null, null)
            }
        }
        if (job?.isActive == false) {
            throw CancellationException("Segmented download cancelled")
        }
        return NetworkResponse.Error.IO(IOException("Part ended early"))
    }

    private suspend fun probe(url: String, requestHeaders: Headers): Probe = try {
        val headRequest = buildRequest(url, requestHeaders, isHead = true)
        val headOutcome = http1Client.executeCancellable(headRequest) { response ->
            when (response.code) {
                in 200..299 -> {
                    val acceptRanges = response.header("Accept-Ranges")?.trim()
                    if (acceptRanges.equals("none", ignoreCase = true)) {
                        return@executeCancellable Probe.NotSegmentable("Server rejects byte ranges")
                    }
                    val encoding = response.header("Content-Encoding")?.trim()
                    val isIdentity = encoding.isNullOrEmpty() || encoding.equals("identity", ignoreCase = true)
                    val contentLength = if (isIdentity) {
                        response.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
                    } else {
                        null
                    }
                    if (contentLength != null && contentLength > 0L && contentLength < minSegmentBytes) {
                        return@executeCancellable Probe.NotSegmentable("Below minimum segment size")
                    }
                    if (acceptRanges.equals("bytes", ignoreCase = true) && contentLength != null && contentLength > 0L) {
                        val validator = validator(response)
                            ?: return@executeCancellable Probe.NotSegmentable("No strong ETag or Last-Modified")
                        Probe.Segmentable(
                            total = contentLength,
                            validator = validator,
                            lastModified = response.headers.getDate("Last-Modified"),
                            etag = response.header("ETag"),
                        )
                    } else {
                        null
                    }
                }

                HTTP_NOT_MODIFIED -> Probe.Direct(response.asNetworkResponse())
                HTTP_BAD_METHOD, HTTP_NOT_IMPLEMENTED -> null
                else -> Probe.Failed(NetworkResponse.Error.Http(response.code))
            }
        }
        headOutcome ?: probeWithRangeGet(url, requestHeaders)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Probe.Failed(e.asNetworkError())
    }

    private suspend fun probeWithRangeGet(url: String, requestHeaders: Headers): Probe {
        val rangeRequest = buildRequest(url, requestHeaders) {
            removeAll("Range")
            inRange(0, 0)
        }
        return http1Client.executeCancellable(rangeRequest) { response ->
            when (response.code) {
                HTTP_PARTIAL -> {
                    if (response.header("Accept-Ranges")?.trim().equals("none", ignoreCase = true)) {
                        return@executeCancellable Probe.NotSegmentable("Server rejects byte ranges")
                    }
                    val total = parseContentRange(response)?.total
                        ?: return@executeCancellable Probe.NotSegmentable("No total size in Content-Range")
                    val validator = validator(response)
                        ?: return@executeCancellable Probe.NotSegmentable("No strong ETag or Last-Modified")
                    Probe.Segmentable(
                        total = total,
                        validator = validator,
                        lastModified = response.headers.getDate("Last-Modified"),
                        etag = response.header("ETag"),
                    )
                }

                in 200..299 -> Probe.NotSegmentable("Server ignored Range header")
                HTTP_NOT_MODIFIED -> Probe.Direct(response.asNetworkResponse())
                HTTP_RANGE_NOT_SATISFIABLE -> Probe.NotSegmentable("Range not satisfiable")
                else -> Probe.Failed(NetworkResponse.Error.Http(response.code))
            }
        }
    }

    private suspend fun <T> retryWhileTransient(
        retryable: (T, Int) -> Boolean,
        block: suspend () -> T,
    ): T {
        var attempt = 0
        while (true) {
            val result = block()
            if (!retryable(result, attempt)) return result
            delay(retryPolicy.backoffDelay(attempt))
            attempt++
        }
    }

    private suspend fun reportProgress(
        bytes: Long,
        total: Long,
        lastReported: AtomicLong,
        block: ProgressListener?,
    ) {
        if (block == null) return
        while (true) {
            val previous = lastReported.get()
            if (bytes <= previous) return
            if (lastReported.compareAndSet(previous, bytes)) {
                block(DataSize(bytes), DataSize(total))
                return
            }
        }
    }

    private fun resumedParts(url: String, target: File, probe: Probe.Segmentable): Parts? {
        val state = stateFile(target)
        if (!state.exists() || target.length() != probe.total) return null
        val saved = try {
            JSON.decodeFromString(SavedState.serializer(), state.readText())
        } catch (_: SerializationException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: IOException) {
            return null
        }
        if (saved.url != url || saved.total != probe.total || saved.validator != probe.validator) {
            return null
        }
        return parseSavedParts(saved.parts, probe.total)
    }

    private fun parseSavedParts(savedParts: List<SavedPart>, total: Long): Parts? {
        if (savedParts.isEmpty()) return null
        val sorted = savedParts.sortedBy { it.start }
        var expectedStart = 0L
        for (part in sorted) {
            if (part.start != expectedStart || part.end < part.start || part.end >= total) {
                return null
            }
            val length = part.end - part.start + 1L
            if (part.done !in 0L..length) return null
            expectedStart = part.end + 1L
        }
        if (expectedStart != total) return null
        return Parts(sorted.map { Part(it.start, it.end, it.done) }, minSplitBytes)
    }

    private fun freshParts(target: File, total: Long): Parts {
        target.parentFile?.mkdirs()
        RandomAccessFile(target, "rw").use { it.setLength(total) }
        val count = (total / minPartBytes).coerceIn(1L, maxSegments.toLong()).toInt()
        val size = total / count
        return Parts(
            initial = List(count) { index ->
                val start = index * size
                val end = if (index == count - 1) total - 1 else start + size - 1
                Part(start, end, 0L)
            },
            minSplitBytes = minSplitBytes,
        )
    }

    private fun saveState(target: File, url: String, probe: Probe.Segmentable, parts: Parts) {
        val state = stateFile(target)
        val payload = JSON.encodeToString(
            SavedState.serializer(),
            SavedState(url, probe.total, probe.validator, parts.snapshot()),
        )
        val temp = File(state.parentFile, "${state.name}.tmp")
        try {
            temp.writeText(payload)
            if (!temp.renameTo(state)) {
                state.writeText(payload)
                temp.delete()
            }
        } catch (_: IOException) {
            temp.delete()
        }
    }

    private fun buildRequest(
        url: String,
        baseHeaders: Headers,
        isHead: Boolean = false,
        extra: Headers.Builder.() -> Unit = {},
    ): Request {
        val headerBuilder = Headers.Builder().addAll(baseHeaders)
        if (headerBuilder["Accept-Encoding"] == null) {
            headerBuilder.set("Accept-Encoding", "identity")
        }
        headerBuilder.extra()
        return Request.Builder()
            .url(url)
            .headers(headerBuilder.build())
            .apply { if (isHead) head() }
            .build()
    }

    private suspend inline fun <T> OkHttpClient.executeCancellable(
        request: Request,
        crossinline onResponse: (Response) -> T,
    ): T {
        val call = newCall(request)
        val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        return try {
            currentCoroutineContext().ensureActive()
            call.execute().use { onResponse(it) }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw e
        } finally {
            handle?.dispose()
        }
    }

    private sealed interface Probe {
        data class Segmentable(
            val total: Long,
            val validator: String,
            val lastModified: Date?,
            val etag: String?,
        ) : Probe

        data class NotSegmentable(val reason: String) : Probe
        data class Direct(val response: NetworkResponse) : Probe
        data class Failed(val error: NetworkResponse.Error) : Probe
    }

    private class PartFailed(val error: NetworkResponse.Error) : Exception()

    private class FileChanged(message: String) : Exception(message)

    @Serializable
    private data class SavedState(
        val url: String,
        val total: Long,
        val validator: String,
        val parts: List<SavedPart>,
    )

    @Serializable
    private data class SavedPart(
        val start: Long,
        val end: Long,
        val done: Long,
    )

    private class Part(
        val start: Long,
        var end: Long,
        var done: Long,
        var inFlight: Long = 0L,
        var claimed: Boolean = false,
    )

    private data class WriteSlice(val position: Long, val length: Int)

    private class Parts(
        initial: List<Part>,
        private val minSplitBytes: Long,
    ) {
        private val parts = initial.toMutableList()

        val size: Int
            @Synchronized get() = parts.size

        @Synchronized
        fun received(): Long = parts.sumOf { it.done }

        @Synchronized
        fun remaining(part: Part): Long = part.end - (part.start + part.done) + 1L

        @Synchronized
        fun remainingRange(part: Part): Pair<Long, Long>? {
            val from = part.start + part.done
            return if (from > part.end) null else from to part.end
        }

        @Synchronized
        fun beginWrite(part: Part, maxBytes: Long): WriteSlice? {
            val position = part.start + part.done
            val available = part.end - position + 1L
            if (available <= 0L) return null
            val length = minOf(maxBytes, available).toInt()
            part.inFlight = length.toLong()
            return WriteSlice(position, length)
        }

        @Synchronized
        fun finishWrite(part: Part, written: Long) {
            part.inFlight = 0L
            part.done += written
        }

        @Synchronized
        fun claim(): Part? {
            parts.firstOrNull { !it.claimed && remaining(it) > 0L }?.let {
                it.claimed = true
                return it
            }
            val slowest = parts.filter { it.claimed }.maxByOrNull { stealable(it) } ?: return null
            val left = stealable(slowest)
            if (left < 2L * minSplitBytes) return null
            val splitAt = slowest.start + slowest.done + slowest.inFlight + left / 2L
            val taken = Part(start = splitAt, end = slowest.end, done = 0L, claimed = true)
            slowest.end = splitAt - 1L
            parts += taken
            return taken
        }

        private fun stealable(part: Part): Long =
            part.end - (part.start + part.done + part.inFlight) + 1L

        @Synchronized
        fun snapshot(): List<SavedPart> = parts.map { SavedPart(it.start, it.end, it.done) }
    }

    companion object {
        const val STATE_SUFFIX = ".segments"
        const val DEFAULT_MIN_SEGMENT_BYTES = 2L * 1024L * 1024L
        const val DEFAULT_MAX_SEGMENTS = 4
        private const val BUFFER_SIZE = 64 * 1024
        private const val REPORT_INTERVAL_MS = 200L
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private val JSON = Json { ignoreUnknownKeys = true }

        internal fun stateFile(target: File): File = File(target.parentFile, "${target.name}$STATE_SUFFIX")
    }
}

private data class ContentRange(val start: Long, val end: Long, val total: Long)

private val CONTENT_RANGE_REGEX = Regex("""^bytes (\d+)-(\d+)/(\d+)$""")

private fun parseContentRange(response: Response): ContentRange? {
    val header = response.header("Content-Range")?.trim() ?: return null
    val match = CONTENT_RANGE_REGEX.matchEntire(header) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].toLongOrNull() ?: return null
    val total = match.groupValues[3].toLongOrNull() ?: return null
    return ContentRange(start, end, total)
}

private fun validator(response: Response): String? =
    response.header("ETag")
        ?.trim()
        ?.takeIf { it.isNotEmpty() && !it.startsWith("W/", ignoreCase = true) }
        ?: response.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }