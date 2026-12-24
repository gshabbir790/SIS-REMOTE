package com.gshabbir.sisassistant

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore

/** Local-only report. No SIS marks are entered or submitted by this workflow. */
object SbaSuggestions {
    fun export(ctx: Context, rows: List<List<String>>, summary: List<List<String>>): Boolean {
        if (!Access.can(ctx, Access.P_SAVE_REPORT)) return false
        return try {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "SBA_First_Term_Suggestions_${Exporter.stamp()}.xlsx")
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SISHelper")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return false
            try {
                ctx.contentResolver.openOutputStream(uri)?.use { Xlsx.write(it, listOf("Suggestions" to rows, "Summary" to summary)) } ?: error("Cannot open report")
            } catch (e: Exception) { ctx.contentResolver.delete(uri, null, null); throw e }
            true
        } catch (_: Exception) { false }
    }
}
