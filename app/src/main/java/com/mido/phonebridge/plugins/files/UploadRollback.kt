package com.mido.phonebridge.plugins.files

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.annotation.VisibleForTesting

/**
 * Remove a document this upload just created, when the transfer failed.
 *
 * **This is the only delete in the plugin, and it is not the DELETE route coming back.** The
 * promise `files` makes is about the human's files; a half-written document from a transfer that
 * stopped is not one they asked for. Leaving it is the worse failure: the Files app shows a
 * complete-looking file, its size is whatever arrived, and nothing marks it truncated. Rolling it
 * back means the notification can say "nothing was kept" and be telling the truth.
 *
 * **It can only ever remove something this call created.** The collision rule refuses an existing
 * name before the document is made, so the URI handed here did not exist a moment earlier.
 *
 * A rollback that itself fails is logged and swallowed: the transfer already failed, and throwing
 * from the cleanup would replace the real error (why the upload stopped) with a secondary one.
 * The response still says nothing was kept only when the removal succeeded — otherwise it says the
 * partial file may remain, which is the honest answer.
 */
internal object UploadRollback {

    /** @return true when the document is gone. False means a partial file may be on disk. */
    fun remove(ctx: Context, uri: Uri): Boolean = try {
        DocumentsContract.deleteDocument(ctx.contentResolver, uri)
    } catch (e: Exception) {
        com.mido.phonebridge.Debug.log(
            "files: could not remove a failed upload (${e.javaClass.simpleName}): ${e.message}"
        )
        false
    }

    /**
     * The sentence the failure notification shows.
     *
     * Two different facts, and conflating them is how a report becomes misleading: "nothing was
     * kept" is only true when the removal happened.
     */
    @VisibleForTesting
    fun failureMessage(written: Long, declared: Long, removed: Boolean, cause: Throwable? = null): String {
        val head = "upload failed after $written of $declared bytes"
        val tail = if (removed) "nothing was kept"
        else "a partial file may remain; delete it in Files"
        // **The CAUSE goes in the message.** Without it a 500 says "upload failed after 3 248 060 of
        // 10 423 699 bytes" and nothing else, which is undebuggable from outside the phone: the
        // exception class is the one fact that separates a SAF write failure from a closed socket
        // from an OOM, and it was being thrown away exactly when it was needed (2026-11-28).
        val why = causeOf(cause)
        return if (why == null) "$head — $tail" else "$head — $tail · $why"
    }

    /**
     * `ClassName: message` for a failure, or null when there is nothing to say.
     *
     * Truncated because the sentence goes into a response the caller reads and into logcat: a
     * provider can put a whole document URI in `getMessage()`, and nothing here needs it.
     */
    fun causeOf(cause: Throwable?): String? {
        if (cause == null) return null
        val text = buildString {
            append(cause.javaClass.name.substringAfterLast('.'))
            cause.message?.let { append(": ").append(it.take(200)) }
            // A wrapped cause names the real fault; the outer one is usually a generic wrapper.
            val inner = cause.cause
            if (inner != null && inner !== cause) {
                append(" ← ").append(inner.javaClass.name.substringAfterLast('.'))
                inner.message?.let { append(": ").append(it.take(200)) }
            }
        }
        return text
    }
}
