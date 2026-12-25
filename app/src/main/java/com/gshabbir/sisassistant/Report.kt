package com.gshabbir.sisassistant

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Exporter {
    /** Creates a file in Downloads/SISHelper. */
    fun saveText(ctx: Context, text: String, name: String): Boolean {
        if (!Access.can(ctx, Access.P_SAVE_REPORT)) return false   // reports are an administrator-controlled permission
        return try {
            val v = ContentValues()
            v.put(MediaStore.Downloads.DISPLAY_NAME, name)
            v.put(MediaStore.Downloads.MIME_TYPE, if (name.endsWith(".csv")) "text/csv" else "text/plain")
            v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SISHelper")
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return false
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            true
        } catch (e: Exception) {
            false
        }
    }

    fun stamp(): String = SimpleDateFormat("HHmmss", Locale.US).format(Date())
}

object Report {
    class Counts {
        var total = 0
        var noMarks = 0
        var withMarks = 0
        var pre = 0       // already in SIS before the app
        var added = 0     // newly added by the app
        var updated = 0   // existing marks changed
        var same = 0      // same marks were already there
        var failed = 0
        var pending = 0
        var oldOk = 0     // earlier runs, no record
    }

    fun counts(c: Context): Counts {
        val k = Counts()
        val recs = Store.records(c)
        for (s in Store.load(c)) {
            k.total++
            if (s.marks.values.all { it.isBlank() }) { k.noMarks++; continue }
            k.withMarks++
            val r = recs[s.formB]
            if (r == null) {
                if ((Store.status(c, s.formB) ?: "").startsWith("OK")) k.oldOk++ else k.pending++
                continue
            }
            val base = r.getOrElse(0) { "?" }
            val kind = r.getOrElse(1) { "" }
            if (kind == "FAIL") { k.failed++; continue }
            if (base == "1") k.pre++ else if (base == "0") k.added++ else k.oldOk++
            if (kind.contains("UPDATED")) k.updated++
            if (kind == "SAME") k.same++
        }
        return k
    }

    private fun q(x: String) = "\"" + x.replace("\"", "\"\"") + "\""

    /** Per-run dual-term report, including skipped and failed students. */
    fun dualCsv(rows: List<List<String>>): String {
        val header = listOf("roll", "name", "section", "form_b", "status", "result", "term1_details", "term2_details")
        return (listOf(header) + rows).joinToString("\n", postfix = "\n") { row -> row.joinToString(",") { q(it) } }
    }

    fun build(c: Context): String {
        val k = counts(c)
        val recs = Store.records(c)
        val sb = StringBuilder()
        val now = SimpleDateFormat("dd-MM-yyyy HH:mm", Locale.US).format(Date())
        fun line(a: String, b: Any) { sb.append(q(a)).append(',').append(b).append('\n') }
        sb.append("SIS Assistant report,").append(now).append('\n')
        line("Tab", Store.scopeLabel())
        line("Total students (CSV)", k.total)
        line("No marks yet (blank in CSV)", k.noMarks)
        line("Students with marks", k.withMarks)
        line("Already in SIS BEFORE the app (at least 1 subject)", k.pre)
        line("NEWLY added by the app (no subject existed before)", k.added)
        line("Existing marks CHANGED (updated)", k.updated)
        line("Same marks were already present (SAME)", k.same)
        line("FAIL", k.failed)
        line("Not processed yet", k.pending)
        if (k.oldOk > 0) line("Earlier runs (no record available)", k.oldOk)
        sb.append('\n')
        sb.append("roll,name,section,form_b,status,existing_before_app,time,result,details\n")
        for (s in Store.load(c)) {
            val name = s.nameSis.ifBlank { s.nameForm }
            val r = recs[s.formB]
            val status: String
            var base = ""
            var time = ""
            var result = ""
            var detail = ""
            if (s.marks.values.all { it.isBlank() }) {
                status = "NO MARKS"
            } else if (r == null) {
                status = if ((Store.status(c, s.formB) ?: "").startsWith("OK")) "OK (earlier run)" else "PENDING"
            } else {
                status = r.getOrElse(1) { "" }
                base = when (r.getOrElse(0) { "?" }) { "1" -> "Yes"; "0" -> "No"; else -> "" }
                time = r.getOrElse(2) { "" }
                result = r.getOrElse(3) { "" }
                detail = r.getOrElse(4) { "" }
            }
            sb.append(q(s.roll)).append(',').append(q(name)).append(',').append(q(s.section)).append(',')
                .append(q(s.formB)).append(',').append(q(status)).append(',').append(q(base)).append(',')
                .append(q(time)).append(',').append(q(result)).append(',').append(q(detail)).append('\n')
        }
        return sb.toString()
    }
}
