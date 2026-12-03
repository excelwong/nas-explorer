package com.example.nasbrowser

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.example.nasbrowser.util.ClipboardState
import com.example.nasbrowser.util.FileClipboard
import com.example.nasbrowser.util.PasteProgress
import com.example.nasbrowser.util.PasteSpec
import com.example.nasbrowser.viewmodel.BrowserViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job as KJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.ArrayDeque

/**
 * Global, strictly sequential queue for 复制 / 剪切 jobs.
 *
 * Why a queue instead of the old PasteBusy flag: with a single "busy" boolean a second paste
 * while a transfer was running was simply rejected ("已有任务在进行中"). ES / Windows behaviour is
 * to accept it and run it after the current one. This object owns that ordering AND the ongoing
 * notification, which is also the permanent "重新唤出进度框" entry after the user taps 隐藏.
 *
 * The notification lives even when the progress dialog is hidden; tapping it returns to the
 * Activity (singleTop) and calls [reshow] on the live job's dialog.
 */
object PasteQueue {
    const val ACTION_SHOW_PASTE = "com.example.nasexplorer.action.SHOW_PASTE_PROGRESS"

    private const val CHANNEL_ID = "nas_paste_progress"
    private const val NOTIF_ID = 2002

    private class PasteJob(
        val fragment: Fragment,
        val act: FragmentActivity,
        val vm: BrowserViewModel,
        val clip: ClipboardState,
        val spec: PasteSpec,
        val ui: PasteProgressUi,
        val onFinished: () -> Unit
    )

    private val lock = Any()
    private val pending = ArrayDeque<PasteJob>()
    private var current: PasteJob? = null

    private var appCtx: Context? = null
    private var nm: NotificationManager? = null

    /** Last snapshot actually written to the shade; guarded by [lock]. */
    private var lastNotified: PasteProgress? = null
    private var lastNotifyMs = 0L

    // -----------------------------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------------------------

    /**
     * Single source of truth for the overall percentage. The dialog and the notification must
     * use the same formula — file count first, bytes only as a fallback — otherwise hiding the
     * dialog appears to change the reported progress.
     */
    fun overallPercent(p: PasteProgress): Int = when {
        p.totalItems > 0 -> (p.doneItems * 100) / p.totalItems
        p.totalBytes > 0L -> ((p.doneBytes * 100L) / p.totalBytes).toInt()
        else -> 0
    }.coerceIn(0, 100)

    fun hasActive(): Boolean = synchronized(lock) { current != null || !pending.isEmpty() }

    fun pendingCount(): Int = synchronized(lock) { pending.size }

    /** Queue one paste; starts it immediately when nothing else is running. */
    fun enqueue(
        fragment: Fragment,
        act: FragmentActivity,
        vm: BrowserViewModel,
        clip: ClipboardState,
        spec: PasteSpec,
        ui: PasteProgressUi,
        onFinished: () -> Unit
    ) {
        ensureNotification(act)
        val job = PasteJob(fragment, act, vm, clip, spec, ui, onFinished)
        val first: PasteJob?
        synchronized(lock) {
            pending.addLast(job)
            first = if (current == null) pending.pollFirst() else null
            if (first != null) current = first
        }
        // A queued job must not survive the Activity that staged it; its clipboard snapshot lives
        // in the job, but the ViewModel / Fragment belong to that Activity.
        act.lifecycleScope.coroutineContext[KJob]?.invokeOnCompletion {
            synchronized(lock) { pending.removeAll { it.act === act } }
        }
        if (first != null) {
            start(first)
        } else {
            Toast.makeText(
                act,
                act.getString(R.string.paste_queued, pendingCount()),
                Toast.LENGTH_LONG
            ).show()
            postNotification(
                act.getString(titleRes(spec)),
                act.getString(R.string.paste_notif_waiting),
                0
            )
        }
    }

    /**
     * Called by the IO thread on EVERY progress snapshot, including while the dialog is hidden.
     * Only the shade update itself is lightly throttled; a completed file or a changed name
     * always gets through immediately.
     */
    fun reportProgress(spec: PasteSpec, p: PasteProgress) {
        val ctx = appCtx ?: return
        val now = System.currentTimeMillis()
        val shouldPost = synchronized(lock) {
            val prev = lastNotified
            val changed = prev == null || prev.doneItems != p.doneItems ||
                prev.totalItems != p.totalItems || prev.currentName != p.currentName
            if (changed || now - lastNotifyMs >= 150L) {
                lastNotified = p
                lastNotifyMs = now
                true
            } else {
                false
            }
        }
        if (!shouldPost) return
        val pct = overallPercent(p)
        val text = ctx.getString(
            R.string.paste_notif_text, p.currentName, pct, p.doneItems, p.totalItems
        )
        postNotification(ctx.getString(titleRes(spec)), text, pct)
    }

    /** Notification tap (or 重新唤出 button): bring back the hidden progress dialog. */
    fun reshow(activity: FragmentActivity) {
        val job = synchronized(lock) { current }
        if (job == null) {
            Toast.makeText(activity, R.string.paste_no_active, Toast.LENGTH_SHORT).show()
            return
        }
        job.ui.reshow(activity)
    }

    // -----------------------------------------------------------------------------------------
    // Scheduling
    // -----------------------------------------------------------------------------------------

    private fun titleRes(spec: PasteSpec) =
        if (spec.move) R.string.paste_title_move else R.string.paste_title_copy

    private fun start(job: PasteJob) {
        // A queued job whose Activity already went away must be dropped, not shown on a dead
        // window (that would throw BadTokenException instead of quietly running the next job).
        if (job.act.isFinishing || job.act.isDestroyed) {
            advance()
            return
        }
        // Windows/ES semantics: the moment a paste actually starts, the staged clipboard is
        // consumed. The job already owns its own snapshot, so clearing the shared clipboard now
        // cannot lose any work. More importantly it restores the normal bottom toolbar
        // (新建 / 搜索 / 刷新 / 视图 / 更多) immediately — tapping 隐藏 on the progress dialog
        // then leaves a fully usable file manager instead of the three-button clipboard bar.
        if (FileClipboard.get() === job.clip) FileClipboard.clear()
        (job.act as? SelectionHost)?.refreshChrome()
        // A new job starts at 0%; its first snapshot must not be swallowed by the previous
        // job's throttle window.
        synchronized(lock) {
            lastNotified = null
            lastNotifyMs = 0L
        }
        job.ui.show()
        postNotification(
            job.act.getString(titleRes(job.spec)),
            job.act.getString(R.string.paste_notif_started),
            0
        )
        job.act.lifecycleScope.launch(Dispatchers.Main) {
            try {
                val summary = withContext(Dispatchers.IO) {
                    job.vm.runPasteTransfer(
                        job.clip, job.spec,
                        ask = { name -> job.ui.askConflict(name) },
                        report = { job.ui.postProgress(it) },
                        cancelled = { job.ui.isCancelled() }
                    )
                }
                job.ui.close()
                if (!job.act.isFinishing && !job.act.isDestroyed) {
                    val msg = when {
                        summary.cancelled ->
                            job.act.getString(R.string.paste_cancelled, summary.ok)
                        summary.failed > 0 -> job.act.getString(
                            R.string.paste_partial,
                            summary.ok, summary.skipped, summary.failed,
                            summary.firstError.orEmpty()
                        )
                        else -> job.act.getString(R.string.paste_done, summary.ok, summary.skipped)
                    }
                    Toast.makeText(job.act, msg, Toast.LENGTH_LONG).show()
                    if (job.spec.skippedDirs > 0) {
                        Toast.makeText(
                            job.act,
                            job.act.getString(R.string.clip_dir_skipped, job.spec.skippedDirs),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    // Fragment may have been swapped by a tab change; only refresh a live one.
                    if (job.fragment.isAdded) job.onFinished()
                }
            } finally {
                job.ui.close()
                // Only consume a clipboard that is still this job's own snapshot. A user may
                // stage a *new* copy while a long transfer runs; that one must survive so it
                // can be pasted later instead of being wiped by the previous job's completion.
                if (FileClipboard.get() === job.clip) FileClipboard.clear()
                if (!job.act.isFinishing && !job.act.isDestroyed) {
                    (job.act as? SelectionHost)?.refreshChrome()
                }
                advance()
            }
        }
    }

    /** Promote the next queued job, or tear down the notification when the queue is empty. */
    private fun advance() {
        val next: PasteJob?
        synchronized(lock) {
            current = null
            next = if (pending.isEmpty()) null else pending.pollFirst()
            current = next
        }
        if (next != null) start(next) else clearNotification()
    }

    // -----------------------------------------------------------------------------------------
    // Notification
    // -----------------------------------------------------------------------------------------

    private fun ensureNotification(ctx: Context) {
        if (appCtx == null) {
            appCtx = ctx.applicationContext
            nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID, "复制 / 移动进度", NotificationManager.IMPORTANCE_LOW
                )
                ch.description = "点击可重新唤出复制 / 移动进度框"
                nm?.createNotificationChannel(ch)
            }
        }
    }

    private fun postNotification(title: String, text: String, pct: Int) {
        val ctx = appCtx ?: return
        val manager = nm ?: return
        val queued = pendingCount()
        val content = if (queued > 0) ctx.getString(R.string.paste_notif_queued, text, queued) else text
        val open = PendingIntent.getActivity(
            ctx,
            0,
            Intent(ctx, MainActivity::class.java).apply {
                action = ACTION_SHOW_PASTE
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(100, pct, false)
        try {
            manager.notify(NOTIF_ID, b.build())
        } catch (_: Exception) {
            // A notification permission denial must never break the transfer itself.
        }
    }

    private fun clearNotification() {
        synchronized(lock) {
            lastNotified = null
            lastNotifyMs = 0L
        }
        try { nm?.cancel(NOTIF_ID) } catch (_: Exception) {}
    }
}
