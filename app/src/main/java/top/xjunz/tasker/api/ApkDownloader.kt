/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api

import android.os.SystemClock
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.xjunz.tasker.BuildConfig
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

/**
 * Snapshot of a running download, emitted at most every
 * [ApkDownloader.PROGRESS_INTERVAL_MS] milliseconds.
 *
 * [total] is -1 when the server did not advertise a content length (the
 * single-stream fallback on a server without range support), in which case
 * the UI should show an indeterminate bar.
 */
data class DownloadProgress(
    val downloaded: Long,
    val total: Long,
    val bytesPerSecond: Long
)

/**
 * Multi-part HTTP downloader for update APKs.
 *
 * GitHub release assets answer range requests (`206 Partial Content` +
 * `Accept-Ranges: bytes`), so the file is split into [PART_COUNT] segments
 * fetched concurrently - a single connection to GitHub from a phone network
 * is slow (a 4 MB APK measured ~48s on our test device), several parallel
 * connections make real use of the available bandwidth. When the server
 * refuses ranges the download transparently falls back to one stream.
 *
 * @author chenyubo10665 2026/11/01
 */
object ApkDownloader {

    private const val PART_COUNT = 4
    private const val PART_ATTEMPTS = 3
    private const val PART_RETRY_DELAY_MILLS = 2000L
    private const val PROGRESS_INTERVAL_MS = 200L
    private const val BUFFER_SIZE = 32 * 1024

    /**
     * Long timeouts on purpose. The shared [Client] caps every request at
     * 5 seconds, which reliably kills multi-megabyte downloads on mobile
     * networks (observed as "Request timeout has expired" after ~5s); and
     * ktor's HttpTimeout plugin defaults its *connect* timeout to 5 seconds
     * too, which the four parallel range requests of a slow phone network
     * easily exceed while the GitHub redirect chain resolves (observed on
     * our test device as "Connect timeout has expired"). The plugin governs
     * all three knobs; socketTimeoutMillis is the idle gap between packets,
     * 60s of which no real download should ever need.
     */
    private val client: HttpClient = HttpClient(CIO) {
        expectSuccess = false
        install(HttpTimeout) {
            requestTimeoutMillis = 300_000
            connectTimeoutMillis = 30_000
            socketTimeoutMillis = 60_000
        }
    }

    /**
     * Downloads [url] into [destination], reporting aggregated progress on
     * [onProgress] (called from worker threads - post to the main thread).
     * Throws [IOException] on any HTTP failure; on cancellation the caller's
     * coroutine scope handles it and partial files are left for the caller
     * to delete.
     */
    suspend fun download(
        url: String,
        destination: File,
        onProgress: (DownloadProgress) -> Unit
    ) {
        // The probe is as exposed to connect flakiness as any segment, and a
        // probe failure used to kill the download outright (observed on our
        // test device: "Connect timeout has expired" on the blob host). Retry
        // it like the segments do.
        var lastError: Throwable? = null
        repeat(PART_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(PART_RETRY_DELAY_MILLS * attempt)
            try {
                val probe = client.get(url) {
                    header(HttpHeaders.Range, "bytes=0-0")
                    defaultHeaders()
                }
                when (probe.status) {
                    HttpStatusCode.PartialContent -> {
                        val total = probe.headers[HttpHeaders.ContentRange]
                            ?.substringAfterLast('/')
                            ?.toLongOrNull()
                            ?: throw IOException("Server did not report the file size")
                        return downloadRanged(url, destination, total, onProgress)
                    }

                    HttpStatusCode.OK -> {
                        // The server ignored the range header; stream the whole
                        // body. Reuse the probe response itself - its 1-byte
                        // sized request actually carries the full file, and
                        // re-issuing a second GET would download everything twice.
                        val total = probe.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: -1L
                        return streamInto(probe, destination, total, onProgress)
                    }

                    else -> throw IOException("HTTP ${probe.status.value}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw IOException("Download rejected after $PART_ATTEMPTS attempts: ${lastError?.message}", lastError)
    }

    private suspend fun downloadRanged(
        url: String,
        destination: File,
        total: Long,
        onProgress: (DownloadProgress) -> Unit
    ) {
        val tracker = ProgressTracker(total, onProgress)
        // Pre-extend so every part can seek straight in. NOTE: the file is
        // already the full length after this, so completeness must be judged
        // by the tracker's written byte count, never by file.length().
        RandomAccessFile(destination, "rw").use { it.setLength(total) }
        coroutineScope {
            val partSize = (total + PART_COUNT - 1) / PART_COUNT
            repeat(PART_COUNT) { index ->
                val start = index * partSize
                if (start >= total) return@repeat
                val end = minOf(total - 1, start + partSize - 1)
                // A part that exhausts its retries fails the whole scope
                // (structured concurrency), which cancels the sibling parts.
                launch(Dispatchers.IO) { fetchRange(url, destination, start, end, tracker) }
            }
        }
        if (tracker.written != total) {
            throw IOException("Incomplete file: ${tracker.written} of $total bytes")
        }
        onProgress(DownloadProgress(total, total, 0L))
    }

    /**
     * Fetches one segment into [destination] at its own offset. A segment
     * that dies mid-flight (connect timeout, dropped socket) is retried up
     * to [PART_ATTEMPTS] times and resumes where it stopped writing, so a
     * transient hiccup on the mobile network costs seconds instead of the
     * whole download.
     */
    private suspend fun fetchRange(
        url: String,
        destination: File,
        start: Long,
        end: Long,
        tracker: ProgressTracker
    ) {
        var written = 0L
        var lastError: Throwable? = null
        repeat(PART_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(PART_RETRY_DELAY_MILLS * attempt)
            val (partWritten, error) = fetchRangeOnce(url, destination, start + written, end, tracker)
            // Bytes written by this attempt count even when it later failed;
            // the next attempt resumes behind them, so nothing is double-fed
            // to the tracker.
            written += partWritten
            if (error == null) return
            lastError = error
        }
        throw IOException(
            "Segment $start-$end failed after $PART_ATTEMPTS attempts: ${lastError?.message}",
            lastError
        )
    }

    /**
     * One attempt at [start, end]. Returns how many bytes were written plus
     * the failure (null on success); a clean early EOF counts as a failure so
     * the caller resumes instead of trusting a short body.
     */
    private suspend fun fetchRangeOnce(
        url: String,
        destination: File,
        start: Long,
        end: Long,
        tracker: ProgressTracker
    ): Pair<Long, Throwable?> {
        if (start > end) return 0L to null
        var written = 0L
        var error: Throwable? = null
        try {
            val response = client.get(url) {
                header(HttpHeaders.Range, "bytes=$start-$end")
                defaultHeaders()
            }
            if (response.status != HttpStatusCode.PartialContent) {
                throw IOException("Range rejected with HTTP ${response.status.value}")
            }
            // One RandomAccessFile per attempt: distinct file descriptors keep
            // the write offsets independent, which is what parallel parts need.
            RandomAccessFile(destination, "rw").use { file ->
                file.seek(start)
                response.bodyAsChannel().toInputStream().use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        file.write(buffer, 0, read)
                        written += read
                        tracker.add(read)
                    }
                }
            }
            if (start + written <= end) {
                throw IOException("Segment truncated at $start+$written of $end")
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            error = t
        }
        return written to error
    }

    private suspend fun streamInto(
        response: io.ktor.client.statement.HttpResponse,
        destination: File,
        total: Long,
        onProgress: (DownloadProgress) -> Unit
    ) {
        val tracker = ProgressTracker(total, onProgress)
        destination.outputStream().use { out ->
            response.bodyAsChannel().toInputStream().use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    tracker.add(read)
                }
            }
        }
        if (total > 0L) {
            onProgress(DownloadProgress(total, total, 0L))
        }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.defaultHeaders() {
        header(HttpHeaders.Accept, "application/vnd.android.package-archive")
        header(HttpHeaders.UserAgent, "AutoTask/${BuildConfig.VERSION_NAME}")
    }

    /**
     * Aggregates bytes from all parts and throttles progress emission to
     * [PROGRESS_INTERVAL_MS]. The speed is an exponential moving average over
     * the emission windows, so it reads steadily instead of flickering.
     */
    private class ProgressTracker(
        private val total: Long,
        private val onProgress: (DownloadProgress) -> Unit
    ) {

        private val done = AtomicLong(0L)
        private val lastEmit = AtomicLong(SystemClock.elapsedRealtime())
        private val lastBytes = AtomicLong(0L)

        /** Total bytes accepted by [add]; the source of truth for completeness. */
        val written: Long get() = done.get()

        // Only the thread that wins the lastEmit CAS reaches this field,
        // so a plain var is safe here.
        private var speed = 0.0

        fun add(bytes: Int) {
            val now = done.addAndGet(bytes.toLong())
            val previousEmit = lastEmit.get()
            val elapsed = SystemClock.elapsedRealtime() - previousEmit
            if (elapsed >= PROGRESS_INTERVAL_MS &&
                lastEmit.compareAndSet(previousEmit, SystemClock.elapsedRealtime())
            ) {
                val delta = now - lastBytes.getAndSet(now)
                val instant = delta * 1000.0 / elapsed
                speed = if (speed <= 0.0) instant else speed * 0.6 + instant * 0.4
                onProgress(DownloadProgress(now, total, speed.toLong()))
            }
        }
    }
}
