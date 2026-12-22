package com.looker.droidify.network

import com.looker.droidify.network.header.ifModifiedSince
import com.looker.droidify.network.header.inRange
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SegmentedDownloaderTest {

    @TempDir
    lateinit var tempDir: File

    private val server = MockWebServer()

    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val fastRetry = DownloadRetryPolicy(
        maxRetries = 2,
        initialDelayMs = 10L,
        backoffMultiplier = 1.0,
        maxDelayMs = 10L,
    )

    private val payload = ByteArray(64 * 1024) { index -> (index * 31 + 7).toByte() }
    private val strongEtag = "\"etag-v1\""

    @BeforeEach
    fun setup() {
        server.start()
    }

    @AfterEach
    fun teardown() {
        server.close()
    }

    private fun url(path: String): String = server.url(path).toString()

    private fun newDownloader(
        minSegmentBytes: Long = 64L * 1024L,
        maxSegments: Int = 4,
    ) = SegmentedDownloader(
        client = client,
        dispatcher = Dispatchers.IO,
        retryPolicy = fastRetry,
        minSegmentBytes = minSegmentBytes,
        maxSegments = maxSegments,
    )

    @Test
    fun `parallel multi-segment download assembles exact payload and removes sidecar`() = runTest {
        val requestedRanges = CopyOnWriteArrayList<String>()
        val ifRangeHeaders = CopyOnWriteArrayList<String?>()
        val concurrentSegments = CountDownLatch(2)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return headResponse(payload.size.toLong(), acceptRanges = "bytes", etag = strongEtag)
                }
                val range = request.headers["Range"] ?: return fullResponse(payload, strongEtag)
                requestedRanges += range
                ifRangeHeaders += request.headers["If-Range"]
                concurrentSegments.countDown()
                concurrentSegments.await(2, TimeUnit.SECONDS)
                return rangeResponse(range, payload, etag = strongEtag)
            }
        }

        val target = File(tempDir, "app.apk")
        val progress = CopyOnWriteArrayList<Pair<Long, Long?>>()
        val outcome = newDownloader().download(
            url = url("/app.apk"),
            target = target,
            block = { received, total -> progress += received.value to total?.value },
        )

        val finished = assertIs<SegmentedDownloader.Outcome.Finished>(outcome)
        val success = assertIs<NetworkResponse.Success>(finished.response)
        assertEquals(200, success.statusCode)
        assertEquals(strongEtag, success.etag)
        assertContentEquals(payload, target.readBytes())
        assertFalse(SegmentedDownloader.stateFile(target).exists(), "Sidecar should be deleted on success")
        assertTrue(requestedRanges.size >= 4, "Expected at least 4 segment requests, got $requestedRanges")
        assertTrue(ifRangeHeaders.all { it == strongEtag }, "Every part must send If-Range=$strongEtag")
        assertEquals(0L, concurrentSegments.count, "Expected parallel HTTP/1.1 segment connections")
        assertTrue(progress.isNotEmpty(), "Expected progress callbacks")
        assertEquals(payload.size.toLong() to payload.size.toLong(), progress.last())
        for (index in 1 until progress.size) {
            assertTrue(
                progress[index].first >= progress[index - 1].first,
                "Progress must be monotonic: $progress",
            )
        }
    }

    @Test
    fun `if-range mismatch returns NotSegmentable and cleans up sidecar`() = runTest {
        val ifRangeHeaders = CopyOnWriteArrayList<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return headResponse(payload.size.toLong(), acceptRanges = "bytes", etag = strongEtag)
                }
                ifRangeHeaders += request.headers["If-Range"]
                return fullResponse(payload, etag = "\"etag-v2\"")
            }
        }

        val target = File(tempDir, "changed.apk")
        val stateFile = SegmentedDownloader.stateFile(target)
        val outcome = newDownloader().download(
            url = url("/changed.apk"),
            target = target,
        )

        assertIs<SegmentedDownloader.Outcome.NotSegmentable>(outcome)
        assertFalse(stateFile.exists(), "Sidecar must be deleted on If-Range mismatch")
        assertFalse(target.exists(), "Partial target must be discarded on If-Range mismatch")
        assertTrue(ifRangeHeaders.isNotEmpty() && ifRangeHeaders.all { it == strongEtag })
    }

    @Test
    fun `missing accept-ranges returns NotSegmentable and cleans stale sidecar`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.method == "HEAD") {
                    headResponse(payload.size.toLong(), acceptRanges = null, etag = strongEtag)
                } else {
                    fullResponse(payload, strongEtag)
                }
        }

        val target = File(tempDir, "no-ranges.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val stateFile = SegmentedDownloader.stateFile(target).apply { writeText("{}") }

        val outcome = newDownloader().download(url = url("/no-ranges.apk"), target = target)

        assertIs<SegmentedDownloader.Outcome.NotSegmentable>(outcome)
        assertFalse(stateFile.exists())
        assertFalse(target.exists())
    }

    @Test
    fun `explicit accept-ranges none returns NotSegmentable and preserves target without sidecar`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                headResponse(payload.size.toLong(), acceptRanges = "none", etag = strongEtag)
        }

        val target = File(tempDir, "ranges-none.apk").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val outcome = newDownloader().download(url = url("/ranges-none.apk"), target = target)

        assertIs<SegmentedDownloader.Outcome.NotSegmentable>(outcome)
        assertContentEquals(byteArrayOf(9, 8, 7), target.readBytes())
    }

    @Test
    fun `missing validator or weak etag returns NotSegmentable`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.url.encodedPath) {
                    "/no-validator" -> headResponse(payload.size.toLong(), acceptRanges = "bytes", etag = null)
                    "/weak-etag" -> headResponse(payload.size.toLong(), acceptRanges = "bytes", etag = "W/\"weak\"")
                    else -> MockResponse(code = 404)
                }
        }

        val noValidatorTarget = File(tempDir, "no-validator.apk")
        assertIs<SegmentedDownloader.Outcome.NotSegmentable>(
            newDownloader().download(url = url("/no-validator"), target = noValidatorTarget),
        )

        val weakEtagTarget = File(tempDir, "weak-etag.apk")
        assertIs<SegmentedDownloader.Outcome.NotSegmentable>(
            newDownloader().download(url = url("/weak-etag"), target = weakEtagTarget),
        )
    }

    @Test
    fun `file smaller than minSegmentBytes returns NotSegmentable`() = runTest {
        val smallPayload = ByteArray(32 * 1024) { it.toByte() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                headResponse(smallPayload.size.toLong(), acceptRanges = "bytes", etag = strongEtag)
        }

        val target = File(tempDir, "small.apk")
        val outcome = newDownloader(minSegmentBytes = 64L * 1024L).download(
            url = url("/small.apk"),
            target = target,
        )

        assertIs<SegmentedDownloader.Outcome.NotSegmentable>(outcome)
    }

    @Test
    fun `resumes from existing partial sidecar fetching only remaining ranges`() = runTest {
        val requestedRanges = CopyOnWriteArrayList<LongRange>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return headResponse(payload.size.toLong(), acceptRanges = "bytes", etag = strongEtag)
                }
                val range = request.headers["Range"] ?: return fullResponse(payload, strongEtag)
                val parsed = parseRangeHeader(range)
                requestedRanges += parsed.first..parsed.second
                return rangeResponse(range, payload, etag = strongEtag)
            }
        }

        val fileUrl = url("/resume.apk")
        val target = File(tempDir, "resume.apk")
        RandomAccessFile(target, "rw").use { file ->
            file.setLength(payload.size.toLong())
            // Part 0 already has bytes 0..8191
            file.seek(0L)
            file.write(payload, 0, 8192)
            // Part 1 is already complete (16384..32767)
            file.seek(16384L)
            file.write(payload, 16384, 16384)
        }

        val escapedUrl = fileUrl.replace("\\", "\\\\").replace("\"", "\\\"")
        val escapedValidator = strongEtag.replace("\\", "\\\\").replace("\"", "\\\"")
        val sidecar = SegmentedDownloader.stateFile(target)
        sidecar.writeText(
            """{"url":"$escapedUrl","total":${payload.size},"validator":"$escapedValidator","parts":[{"start":0,"end":16383,"done":8192},{"start":16384,"end":32767,"done":16384},{"start":32768,"end":49151,"done":0},{"start":49152,"end":65535,"done":0}]}""",
        )

        val progress = CopyOnWriteArrayList<Long>()
        val outcome = newDownloader().download(
            url = fileUrl,
            target = target,
            block = { received, _ -> progress += received.value },
        )

        val finished = assertIs<SegmentedDownloader.Outcome.Finished>(outcome)
        assertIs<NetworkResponse.Success>(finished.response)
        assertContentEquals(payload, target.readBytes())
        assertFalse(sidecar.exists(), "Sidecar must be removed after resumed completion")
        assertTrue(requestedRanges.isNotEmpty())
        assertTrue(
            requestedRanges.none { it.overlaps(0L..8191L) || it.overlaps(16384L..32767L) },
            "Must not re-fetch already downloaded ranges, got $requestedRanges",
        )
        assertTrue(progress.first() >= 24576L, "Expected progress to start from resumed bytes, got $progress")
        assertEquals(payload.size.toLong(), progress.last())
    }

    @Test
    fun `falls back to GET Range probe when HEAD returns 405 and accepts Last-Modified validator`() = runTest {
        val lastModified = "Wed, 21 Oct 2015 07:28:00 GMT"
        val methods = CopyOnWriteArrayList<String?>()
        val ifRangeHeaders = CopyOnWriteArrayList<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                methods += request.method
                if (request.method == "HEAD") {
                    return MockResponse(code = 405)
                }
                val range = request.headers["Range"] ?: return fullResponse(payload, etag = null, lastModified = lastModified)
                if (range != "bytes=0-0") {
                    ifRangeHeaders += request.headers["If-Range"]
                }
                return rangeResponse(range, payload, etag = null, lastModified = lastModified)
            }
        }

        val target = File(tempDir, "head-405.apk")
        val outcome = newDownloader().download(url = url("/head-405.apk"), target = target)

        val finished = assertIs<SegmentedDownloader.Outcome.Finished>(outcome)
        assertIs<NetworkResponse.Success>(finished.response)
        assertContentEquals(payload, target.readBytes())
        assertTrue(methods.contains("HEAD"))
        assertTrue(ifRangeHeaders.isNotEmpty() && ifRangeHeaders.all { it == lastModified })
    }

    @Test
    fun `OkHttpDownloader bypasses SegmentedDownloader for Range, If-None-Match, and If-Modified-Since`() = runTest {
        val recordedRequests = CopyOnWriteArrayList<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recordedRequests += request
                if (request.method == "HEAD") {
                    return headResponse(payload.size.toLong(), acceptRanges = "bytes", etag = strongEtag)
                }
                if (request.headers["If-None-Match"] == strongEtag || request.headers["If-Modified-Since"] != null) {
                    return MockResponse(code = 304)
                }
                val range = request.headers["Range"] ?: return fullResponse(payload, strongEtag)
                return rangeResponse(range, payload, etag = strongEtag)
            }
        }

        val downloader = OkHttpDownloader(
            client = client,
            dispatcher = Dispatchers.IO,
            retryPolicy = fastRetry,
            segmentedDownloader = newDownloader(minSegmentBytes = 16L * 1024L, maxSegments = 4),
        )

        val rangeTarget = File(tempDir, "range.bin")
        val rangeResponse = downloader.downloadToFile(
            url = url("/file.apk"),
            target = rangeTarget,
            headers = { inRange(100, 199) },
        )
        assertIs<NetworkResponse.Success>(rangeResponse)
        assertEquals(206, rangeResponse.statusCode)
        assertEquals(1, recordedRequests.size)
        assertEquals("GET", recordedRequests.single().method)
        assertEquals("bytes=100-199", recordedRequests.single().headers["Range"])
        assertContentEquals(payload.copyOfRange(100, 200), rangeTarget.readBytes())

        recordedRequests.clear()
        val etagTarget = File(tempDir, "etag.json")
        val etagResponse = downloader.downloadToFile(
            url = url("/file.apk"),
            target = etagTarget,
            headers = { add("If-None-Match", strongEtag) },
        )
        assertIs<NetworkResponse.Success>(etagResponse)
        assertEquals(304, etagResponse.statusCode)
        assertEquals(1, recordedRequests.size)
        assertEquals("GET", recordedRequests.single().method)
        assertEquals(strongEtag, recordedRequests.single().headers["If-None-Match"])

        recordedRequests.clear()
        val imsHeader = "Wed, 21 Oct 2015 07:28:00 GMT"
        val imsTarget = File(tempDir, "ims.json")
        val imsResponse = downloader.downloadToFile(
            url = url("/file.apk"),
            target = imsTarget,
            headers = { ifModifiedSince(imsHeader) },
        )
        assertIs<NetworkResponse.Success>(imsResponse)
        assertEquals(304, imsResponse.statusCode)
        assertEquals(1, recordedRequests.size)
        assertEquals("GET", recordedRequests.single().method)
        assertEquals(imsHeader, recordedRequests.single().headers["If-Modified-Since"])

        recordedRequests.clear()
        val fullTarget = File(tempDir, "segmented-via-downloader.apk")
        val fullResponse = downloader.downloadToFile(
            url = url("/file.apk"),
            target = fullTarget,
        )
        assertIs<NetworkResponse.Success>(fullResponse)
        assertEquals(200, fullResponse.statusCode)
        assertContentEquals(payload, fullTarget.readBytes())
        assertTrue(recordedRequests.any { it.headers["If-Range"] == strongEtag })
        assertFalse(SegmentedDownloader.stateFile(fullTarget).exists())
    }

    private fun headResponse(
        contentLength: Long,
        acceptRanges: String?,
        etag: String?,
        lastModified: String? = null,
    ): MockResponse = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Length", contentLength.toString())
        .apply {
            if (acceptRanges != null) addHeader("Accept-Ranges", acceptRanges)
            if (etag != null) addHeader("ETag", etag)
            if (lastModified != null) addHeader("Last-Modified", lastModified)
        }
        .build()

    private fun fullResponse(
        bytes: ByteArray,
        etag: String?,
        lastModified: String? = null,
    ): MockResponse = MockResponse.Builder()
        .code(200)
        .apply {
            if (etag != null) addHeader("ETag", etag)
            if (lastModified != null) addHeader("Last-Modified", lastModified)
        }
        .body(Buffer().write(bytes))
        .build()

    private fun rangeResponse(
        rangeHeader: String,
        bytes: ByteArray,
        etag: String?,
        lastModified: String? = null,
    ): MockResponse {
        val (start, rawEnd) = parseRangeHeader(rangeHeader)
        val end = rawEnd.coerceAtMost(bytes.lastIndex.toLong()).toInt()
        val startInt = start.toInt()
        val length = end - startInt + 1
        return MockResponse.Builder()
            .code(206)
            .addHeader("Accept-Ranges", "bytes")
            .addHeader("Content-Range", "bytes $startInt-$end/${bytes.size}")
            .apply {
                if (etag != null) addHeader("ETag", etag)
                if (lastModified != null) addHeader("Last-Modified", lastModified)
            }
            .body(Buffer().write(bytes, startInt, length))
            .build()
    }

    private fun parseRangeHeader(header: String): Pair<Long, Long> {
        val match = RANGE_REGEX.matchEntire(header.trim())
            ?: error("Unexpected Range header: $header")
        return match.groupValues[1].toLong() to match.groupValues[2].toLong()
    }

    private fun LongRange.overlaps(other: LongRange): Boolean =
        first <= other.last && other.first <= last

    private companion object {
        val RANGE_REGEX = Regex("""^bytes=(\d+)-(\d+)$""")
    }
}