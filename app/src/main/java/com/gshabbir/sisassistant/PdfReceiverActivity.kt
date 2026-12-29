package com.gshabbir.sisassistant

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import java.util.concurrent.LinkedBlockingQueue

/** Invisible "PDF viewer": takes the student list from SIS without showing it, then closes. */
class PdfReceiverActivity : Activity() {
    companion object {
        @Volatile var waiting: LinkedBlockingQueue<ByteArray>? = null
        @Volatile var closedAt = 0L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        val queue = waiting
        try {
            if (uri != null && queue != null) {
                contentResolver.openInputStream(uri)?.use { queue.offer(it.readBytes()) }
            } else if (uri != null && System.currentTimeMillis() - closedAt > 600_000) {
                // Not our request: pass the file on to a normal PDF viewer.
                val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(view, "Open PDF")
                    .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this, PdfReceiverActivity::class.java))))
            }
        } catch (_: Exception) {
        } finally {
            finish()
        }
    }
}
