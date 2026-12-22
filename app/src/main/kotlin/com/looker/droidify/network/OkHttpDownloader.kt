package com.looker.droidify.network

import com.looker.droidify.network.header.inRange
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection.HTTP_NOT_MODIFIED
import java.net.SocketTimeoutException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSink
import okio.BufferedSource
import okio.appendingSink
import okio.buffer
import okio.sink

internal class OkHttpDownloader(
    private val client: OkHttpClient,
    private val dispatcher: CoroutineDispatcher,
    private val retryPolicy: DownloadRetryPolicy = DownloadRetryPolicy(),
    private val segmentedDownloader: SegmentedDownloader = SegmentedDownloader(
        client = client,
        dispatcher = dispatcher,
        retryPolicy = retryPolicy,
    ),
) : Downloader {

    override suspend fun headCall(
        url: String,
        headers: Headers.Builder.() -> Unit,
    ): NetworkResponse = withContext(dispatcher) {
        val headRequest = request(url, headers)
            .head()
            .build()
        client.newCall(headRequest).execute().use { it.asNetworkResponse() }
    }

    override suspend fun downloadToFile(
        url: String,
        target: File,
        headers: Headers.Builder.() -> Unit,
        block: ProgressListener?,
    ): NetworkResponse = withContext(dispatcher) {
        val requestHeaders = Headers.Builder().apply(headers).build()
        val bypassSegmentation = requestHeaders["Range"] != null ||
            requestHeaders["If-None-Match"] != null ||
            requestHeaders["If-Modified-Since"] != null ||
            (target.length() > 0L && !SegmentedDownloader.stateFile(target).exists())
        if (!bypassSegmentation) {
            when (
                val outcome = segmentedDownloader.download(
                    url = url,
                    target = target,
                    headers = { addAll(requestHeaders) },
                    block = block,
                )
            ) {
                is SegmentedDownloader.Outcome.Finished -> return@withContext outcome.response
                SegmentedDownloader.Outcome.NotSegmentable -> Unit
            }
        }
        var attempt = 0
        while (true) {
            val response = executeDownload(url, target, { addAll(requestHeaders) }, block)
            if (response is NetworkResponse.Success || !retryPolicy.shouldRetry(response, attempt)) {
                return@withContext response
            }
            delay(retryPolicy.backoffDelay(attempt))
            attempt++
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable")
    }

    private suspend fun executeDownload(
        url: String,
        target: File,
        headers: Headers.Builder.() -> Unit,
        block: ProgressListener?,
    ): NetworkResponse = withContext(dispatcher) {
        try {
            val fileSize = target.length()
            val request = request(url) {
                if (fileSize > 0) inRange(fileSize)
                headers()
            }.build()
            client.newCall(request).execute().use { response ->
                val code = response.code
                if (code == 416) {
                    target.delete()
                    return@use NetworkResponse.Error.Http(416)
                }
                val networkResponse = response.asNetworkResponse()
                if (networkResponse !is NetworkResponse.Success) return@use networkResponse

                val isPartial = code == 206
                val sink = if (isPartial && fileSize > 0) {
                    target.appendingSink().buffer()
                } else {
                    target.sink().buffer()
                }
                val alreadyRead = if (isPartial) fileSize else 0L

                sink.use { bufferedSink ->
                    response.body.source().copyTo(
                        sink = bufferedSink,
                        alreadyRead = alreadyRead,
                        contentLength = response.body.contentLength().takeIf { it >= 0 },
                        block = block,
                    )
                }
                networkResponse
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.asNetworkError()
        }
    }

    private suspend fun BufferedSource.copyTo(
        sink: BufferedSink,
        alreadyRead: Long,
        contentLength: Long?,
        block: ProgressListener?,
    ) = withContext(dispatcher) {
        var totalRead = 0L
        while (true) {
            val read = read(sink.buffer, DEFAULT_BUFFER_SIZE.toLong())
            if (read == -1L) break
            sink.emitCompleteSegments()
            totalRead += read
            block?.invoke(
                DataSize(totalRead + alreadyRead),
                contentLength?.let { DataSize(it + alreadyRead) },
            )
        }
    }

    private fun request(
        url: String,
        headers: Headers.Builder.() -> Unit,
    ): Request.Builder = Request.Builder()
        .url(url)
        .headers(Headers.Builder().apply(headers).build())
}

internal fun Response.asNetworkResponse(): NetworkResponse =
    if (isSuccessful || code == HTTP_NOT_MODIFIED) {
        NetworkResponse.Success(
            statusCode = code,
            lastModified = headers.getDate("Last-Modified"),
            etag = header("ETag"),
            contentLength = header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0L },
        )
    } else {
        NetworkResponse.Error.Http(code)
    }

internal fun Exception.asNetworkError(): NetworkResponse.Error = when (this) {
    is SocketTimeoutException -> NetworkResponse.Error.SocketTimeout(this)
    is ConnectException -> NetworkResponse.Error.ConnectionTimeout(this)
    is IOException -> NetworkResponse.Error.IO(this)
    else -> NetworkResponse.Error.Unknown(this)
}
