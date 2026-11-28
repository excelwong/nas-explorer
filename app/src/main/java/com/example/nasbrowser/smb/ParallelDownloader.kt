package com.example.nasbrowser.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.share.File as SmbjFile
import java.io.RandomAccessFile
import java.util.EnumSet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Multi-connection parallel download of ONE large file (v4.1.18).
 *
 * Why: over a high-latency link (Tailscale / VPN) a single SMB READ stream is dominated by
 * round-trips — one 1-4 MB READ per RTT. Splitting the file into N byte ranges and issuing N READs
 * on N independent pooled connections overlaps those round-trips, so throughput scales roughly
 * with N until the link saturates. This is the SMB equivalent of a multi-part downloader.
 *
 * Design:
 *  - A single [RandomAccessFile] (the `.part` staging file) is written at absolute offsets by all
 *    workers; `seek`+`write` is guarded by [writeLock] so ranges never interleave.
 *  - Every range independently retries on a dead/torn session: retire that share, back off, borrow
 *    a fresh one and resume from the exact byte offset — no restarting the whole file.
 *  - Cancellation is checked between chunks and the partial file is left intact for resume.
 */
object ParallelDownloader {

    /** Files below this size are not worth the thread/pool overhead — caller uses the serial path. */
    const val MIN_PARALLEL_SIZE = 8L * 1024 * 1024
    /** Bytes per READ per worker. Matches smbj's negotiated buffer (capped at 4 MB). */
    private const val CHUNK = 1024 * 1024

    data class Result(val bytes: Long, val cancelled: Boolean, val error: Throwable?)

    /**
     * Download [remotePath] (already known to be [size] bytes) into [part], which is opened "rw"
     * and where [startAt] bytes may already exist from a previous run (resume).
     *
     * [isCancelled] is polled between chunks; [onBytes] receives the number of freshly written
     * bytes each chunk (called under [writeLock], so implementations must be quick/non-blocking).
     */
    fun download(
        pool: SmbConnectionPool,
        share: String,
        remotePath: String,
        size: Long,
        part: RandomAccessFile,
        startAt: Long,
        workers: Int,
        isCancelled: () -> Boolean,
        onBytes: (Long) -> Unit
    ): Result {
        val smbPath = remotePath.replace('/', '\\').trim('\\')
        val written = AtomicLong(0L)
        val cancelled = AtomicBoolean(false)
        val firstError = AtomicReference<Throwable?>(null)
        val writeLock = Any()

        // Pre-size the part file so every worker can seek anywhere without a short file.
        if (part.length() < size) {
            synchronized(writeLock) { part.setLength(size) }
        }

        val n = workers.coerceIn(1, 8)
        val span = (size - startAt) / n
        val latch = CountDownLatch(n)
        val threads = mutableListOf<Thread>()

        for (i in 0 until n) {
            val from = startAt + span * i
            val to = if (i == n - 1) size else from + span
            if (from >= to) { latch.countDown(); continue }
            val t = Thread({
                try {
                    downloadRange(
                        pool, share, smbPath, from, to, part, writeLock,
                        written, cancelled, firstError, isCancelled, onBytes
                    )
                } catch (e: Throwable) {
                    firstError.compareAndSet(null, e)
                } finally {
                    latch.countDown()
                }
            }, "smb-dl-$i")
            threads.add(t)
            t.start()
        }

        latch.await()
        // Threads are short-lived; no explicit join needed after the latch, but join to be safe.
        threads.forEach { try { it.join(1000L) } catch (_: Exception) {} }

        val err = firstError.get()
        return when {
            cancelled.get() -> Result(startAt + written.get(), true, null)
            err != null -> Result(startAt + written.get(), false, err)
            else -> Result(size, false, null)
        }
    }

    private fun downloadRange(
        pool: SmbConnectionPool,
        share: String,
        smbPath: String,
        from: Long,
        to: Long,
        part: RandomAccessFile,
        writeLock: Any,
        written: AtomicLong,
        cancelled: AtomicBoolean,
        firstError: AtomicReference<Throwable?>,
        isCancelled: () -> Boolean,
        onBytes: (Long) -> Unit
    ) {
        var offset = from
        var consecutiveFailures = 0
        while (offset < to) {
            if (isCancelled() || cancelled.get() || firstError.get() != null) {
                cancelled.set(true)
                return
            }
            var ds: com.hierynomus.smbj.share.DiskShare? = null
            var discard = false
            var file: SmbjFile? = null
            try {
                ds = pool.acquireShare(share)
                file = ds.openFile(
                    smbPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                    SMB2CreateDisposition.FILE_OPEN,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
                )
                val buf = ByteArray(CHUNK)
                while (offset < to) {
                    if (isCancelled() || cancelled.get() || firstError.get() != null) {
                        cancelled.set(true)
                        return
                    }
                    val want = minOf(CHUNK.toLong(), to - offset).toInt()
                    val n = file.read(buf, offset, 0, want)
                    if (n <= 0) break // EOF before `to`: let the caller's size gate catch a short file.
                    synchronized(writeLock) {
                        part.seek(offset)
                        part.write(buf, 0, n)
                        written.addAndGet(n.toLong())
                        onBytes(n.toLong())
                    }
                    offset += n
                    consecutiveFailures = 0
                }
                if (offset < to) {
                    // Server ended early — treat as a transient so the outer retry reconnects.
                    throw java.io.IOException("Unexpected end of stream ($offset/$to)")
                }
                return
            } catch (e: Throwable) {
                if (e is InterruptedException || isCancelled()) { cancelled.set(true); return }
                if (!SmbConnectionPool.isTransportFailure(e)) {
                    firstError.compareAndSet(null, e)
                    return
                }
                consecutiveFailures++
                if (consecutiveFailures > 30) {
                    firstError.compareAndSet(null, e)
                    return
                }
                discard = true
                val backoff = minOf(300L * consecutiveFailures, 5000L)
                try { Thread.sleep(backoff) } catch (_: InterruptedException) {
                    cancelled.set(true); return
                }
            } finally {
                try { file?.close() } catch (_: Exception) {}
                ds?.let { d -> if (discard) pool.retireShare(share, d) else pool.releaseShare(share, d) }
            }
        }
    }

    /** Read the server's authoritative file length; falls back to the listing size on error. */
    fun remoteSize(pool: SmbConnectionPool, share: String, path: String, fallback: Long): Long = try {
        val smbPath = path.replace('/', '\\').trim('\\')
        pool.withShare(share) { ds ->
            ds.getFileInformation(smbPath, FileStandardInformation::class.java).endOfFile
        }.let { if (it > 0) it else fallback }
    } catch (_: Exception) {
        fallback
    }
}
