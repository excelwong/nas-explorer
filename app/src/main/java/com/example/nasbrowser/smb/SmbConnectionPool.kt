package com.example.nasbrowser.smb

import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A pool of authenticated SMB (DiskShare) connections used for concurrent downloads.
 *
 * The pool is share-aware: each distinct share gets its own bounded queue of [size]
 * connections, so multiple files can be pulled in parallel (each on its own SMB session) and
 * the pool transparently serves whichever share a download belongs to.
 *
 * Tailscale resilience (v4.1.18): an idle SMB session over a VPN is frequently torn down by the
 * tunnel without a clean FIN. Any later call on that dead [DiskShare] throws
 * `SMBRuntimeException("DiskShare has already been closed")` (from smbj's Share.checkOpen).
 * Two things make that recoverable:
 *  1. [isTransportFailure] recognises that exact message (plus the usual broken-pipe family).
 *  2. [withShare] retries the block several times with a small backoff, retiring ONLY the bad
 *     share each time. It must never close the whole pool: with several parallel downloads,
 *     killing one worker's share would break every other worker's in-flight READ.
 */
class SmbConnectionPool(
    private val host: String,
    private val username: String,
    private val password: String,
    private val domain: String = "",
    private val size: Int = 3
) {
    private val config: SmbConfig = SmbConfig.builder()
        // SMB 3.1.1 first. Synology DSM supports it; older servers fall back through the list.
        .withDialects(
            SMB2Dialect.SMB_3_1_1,
            SMB2Dialect.SMB_3_0_2,
            SMB2Dialect.SMB_3_0,
            SMB2Dialect.SMB_2_1,
            SMB2Dialect.SMB_2_0_2
        )
        .withMultiProtocolNegotiate(true)
        .withSigningRequired(false)
        .withEncryptData(false)
        .withDfsEnabled(false)
        // Larger read/write buffers = fewer SMB READ/WRITE round-trips, which matters most on
        // high-latency links (Tailscale). withNegotiatedBufferSize caps this at what the server
        // actually advertises, so we never send a READ larger than the negotiated maxReadSize.
        .withReadBufferSize(4 * 1024 * 1024)
        .withWriteBufferSize(4 * 1024 * 1024)
        .withNegotiatedBufferSize()
        // Per-request timeout. Short enough to fail a dead session quickly, long enough for a
        // spun-down NAS disk to wake up. Cancellation does not depend on it.
        .withTimeout(20, TimeUnit.SECONDS)
        .build()

    private val client = SMBClient(config)
    private val queues = mutableMapOf<String, LinkedBlockingQueue<DiskShare>>()
    private val queuesLock = Any()
    private val created = mutableListOf<Pair<Session, Connection>>()
    /** Track all DiskShare objects ever created, including borrowed ones, for forced close. */
    private val allShares = mutableListOf<DiskShare>()
    private val allSharesLock = Any()

    private fun getQueue(share: String): LinkedBlockingQueue<DiskShare> = synchronized(queuesLock) {
        queues[share] ?: run {
            val q = LinkedBlockingQueue<DiskShare>(size)
            repeat(size) { q.add(createShare(share)) }
            synchronized(allSharesLock) { allShares.addAll(q.toList()) }
            queues[share] = q
            q
        }
    }

    private fun createShare(share: String): DiskShare {
        val conn = client.connect(host)
        val session = conn.authenticate(
            AuthenticationContext(username, password.toCharArray(), domain.ifBlank { null })
        )
        created.add(session to conn)
        return session.connectShare(share) as DiskShare
    }

    companion object {
        /**
         * True when the error means the SMB session/share itself is unusable and must be rebuilt.
         *
         * smbj throws `SMBRuntimeException("<Class> has already been closed")` when a call is made
         * on a share whose transport died (classic over Tailscale after the phone sleeps). BUT
         * `SMBApiException` (permission denied, path not found, ...) also extends
         * `SMBRuntimeException` — those are real server answers and must NOT be retried as network
         * blips. So we match the closed/broken-pipe message explicitly rather than the type.
         */
        fun isTransportFailure(e: Throwable): Boolean {
            var t: Throwable? = e
            var depth = 0
            while (t != null && depth++ < 12) {
                val cls = t.javaClass.name
                val msg = t.message.orEmpty()
                if (cls.contains("TransportException") ||
                    cls.contains("SocketException") ||
                    cls.contains("EOFException") ||
                    msg.contains("Broken pipe", true) ||
                    msg.contains("Connection reset", true) ||
                    msg.contains("Connection refused", true) ||
                    msg.contains("Socket closed", true) ||
                    msg.contains("Stream closed", true) ||
                    msg.contains("has already been closed", true) ||
                    msg.contains("has been closed", true) ||
                    msg.contains("session has been closed", true) ||
                    msg.contains("not connected", true) ||
                    msg.contains("Unexpected end of stream", true) ||
                    msg.contains("Read timed out", true)
                ) return true
                t = t.cause
            }
            return false
        }
    }

    /**
     * Borrow a dedicated SMB share for [share] for the duration of [block]; safe for concurrent
     * use. A session can be silently killed by the tunnel; on a transport failure we retire ONLY
     * that share, open a fresh one and retry, up to [attempts] times with a short backoff. We
     * deliberately do NOT close other pooled shares: parallel downloads hold their own handles
     * and closing them would cascade "has already been closed" into every worker.
     */
    fun <T> withShare(share: String, attempts: Int = 4, block: (DiskShare) -> T): T {
        var last: Exception? = null
        repeat(attempts) { i ->
            var ds: DiskShare? = null
            var discard = false
            try {
                ds = acquireShare(share)
                return block(ds)
            } catch (e: Exception) {
                if (!isTransportFailure(e) || i == attempts - 1) throw e
                last = e
                discard = true
                try { Thread.sleep(minOf(250L * (i + 1), 2000L)) } catch (_: InterruptedException) {}
            } finally {
                ds?.let { d -> if (discard) retireShare(share, d) else releaseShare(share, d) }
            }
        }
        throw last ?: IllegalStateException("SMB 操作失败")
    }

    /**
     * Run [block] on a BRAND-NEW SMB session, closed immediately afterwards.
     *
     * Rename / soft-delete is rare but stateful: after one rename the pooled share can carry a
     * stale handle, or the tunnel can silently drop the session. Reusing that share made a
     * multi-file delete succeed for the first entry and fail for every following one on
     * Tailscale. A fresh session per entry costs one handshake but removes all shared state.
     * Unlike [withShare], this retries on ANY exception — including server errors that are not
     * in the transport-failure list — because the goal here is to finish the whole batch.
     */
    fun <T> withFreshShare(share: String, attempts: Int = 3, block: (DiskShare) -> T): T {
        var last: Exception? = null
        for (i in 0 until attempts) {
            var ds: DiskShare? = null
            var retry = false
            try {
                ds = createShare(share)
                return block(ds)
            } catch (e: Exception) {
                last = e
                retry = i < attempts - 1
                if (retry) {
                    try { Thread.sleep(250L * (i + 1)) } catch (_: InterruptedException) {}
                }
            } finally {
                ds?.let { d -> try { d.close() } catch (_: Exception) {} }
            }
            if (!retry) break
        }
        throw last ?: IllegalStateException("SMB 操作失败")
    }

    /**
     * Borrow a share without the auto-release scope; pair with [releaseShare] once done. Use this
     * when the caller's recovery logic needs to throw out of the borrow scope (e.g. network
     * errors that should rebuild the pool and retry).
     *
     * If the queue is empty because several shares were retired while the tunnel was down, try to
     * open a fresh session on demand rather than blocking forever on take(). */
    fun acquireShare(share: String): DiskShare {
        val q = getQueue(share)
        return q.poll() ?: try {
            createShare(share).also { synchronized(allSharesLock) { allShares.add(it) } }
        } catch (e: Exception) {
            // Tunnel still down. Back off slightly, then try the queue again; if still empty the
            // caller's own retry loop will handle it. Never block indefinitely.
            try { Thread.sleep(200L) } catch (_: InterruptedException) {}
            q.poll() ?: throw e
        }
    }

    fun releaseShare(share: String, ds: DiskShare) {
        val q = synchronized(queuesLock) { queues[share] } ?: run {
            try { ds.close() } catch (_: Exception) {}
            return
        }
        // If the pool was closed (queue cleared mid-flight), drop the share rather than re-queueing.
        if (!q.offer(ds)) {
            try { ds.close() } catch (_: Exception) {}
        }
    }

    /**
     * Permanently retire one dead share and replace it in the pool. Never close the client or
     * other sessions: that is what caused the "disk share has been closed" storm when several
     * files were being copied at once. A replacement is built lazily on the next take() to keep
     * this call non-blocking (rebuilding a session may itself fail if the tunnel is still down).
     */
    fun retireShare(share: String, ds: DiskShare) {
        synchronized(allSharesLock) { allShares.remove(ds) }
        try { ds.close() } catch (_: Exception) {}
        val q = synchronized(queuesLock) { queues[share] } ?: return
        // take() already removed ds from q; fill the hole with a fresh share so the pool keeps
        // its concurrency. If the network is still down, leave it short — a later acquireShare
        // will block briefly, which is preferable to handing out another dead share.
        try {
            val fresh = createShare(share)
            synchronized(allSharesLock) { allShares.add(fresh) }
            q.offer(fresh)
        } catch (_: Exception) {
        }
    }

    fun close() {
        synchronized(allSharesLock) {
            allShares.toList().forEach { ds -> try { ds.close() } catch (_: Exception) {} }
            allShares.clear()
        }
        queues.values.forEach { q ->
            q.clear()
        }
        queues.clear()
        created.forEach { (session, conn) ->
            try { session.close() } catch (_: Exception) {}
            try { conn.close() } catch (_: Exception) {}
        }
        created.clear()
        try { client.close() } catch (_: Exception) {}
    }
}
