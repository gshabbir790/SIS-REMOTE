package com.gshabbir.sisassistant

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import org.json.JSONObject

/** Read-only check of saved SBA marks (1st and 2nd Term) against the imported SBA files. */
object SbaVerification {
    private fun prefs(c: Context) = c.getSharedPreferences("sba_verification_v1", Context.MODE_PRIVATE)
    fun key(s: Student) = s.formB.ifBlank { "roll-" + s.roll }
    fun students(c: Context): List<Student> = Store.load(c, "sba1")
    fun get(c: Context, s: Student): JSONObject? = prefs(c).getString(key(s), null)?.let { JSONObject(it) }
    fun save(c: Context, s: Student, r: JSONObject) { prefs(c).edit().putString(key(s), r.toString()).commit() }
    fun clear(c: Context) { prefs(c).edit().clear().commit() }

    private fun same(a: String, b: String) =
        a.equals(b, true) || (a.toDoubleOrNull() != null && a.toDoubleOrNull() == b.toDoubleOrNull())

    fun export(c: Context): Boolean {
        if (!Access.can(c, Access.P_SAVE_REPORT)) return false
        val second = Store.secondTerm(c)
        val rows = mutableListOf(listOf("Roll / Enrollment", "Student", "B-Form", "Section", "Status", "Details"))
        val marks = mutableListOf(listOf("Roll / Enrollment", "Student", "Section", "Term", "Subject",
            "SIS marks", "Total", "File marks", "Result"))
        val count = linkedMapOf<String, Int>()
        for (s in students(c)) {
            val r = get(c, s)
            var status = r?.optString("status") ?: "NOT PROCESSED"
            val issues = mutableListOf<String>()
            if (status == "READ") {
                for ((term, file) in listOf("1st" to s.marks, "2nd" to second[s.formB]?.marks.orEmpty())) {
                    val sis = r!!.getJSONObject(term)
                    for (name in sis.keys()) {
                        val (got, total) = sis.getString(name).split("|")
                        val want = file.entries.firstOrNull { it.key.equals(name, true) }?.value.orEmpty()
                        val res = when {
                            got.isBlank() -> "NOT SAVED"
                            want.isBlank() -> "SAVED (not in file)"
                            same(got, want) -> "MATCH"
                            else -> "DIFFERENT"
                        }
                        if (res == "NOT SAVED" || res == "DIFFERENT") issues.add("$term $name $res")
                        marks.add(listOf(s.roll, s.nameSis, s.section, term, name, got, total, want, res))
                    }
                }
                status = if (issues.isEmpty()) "VERIFIED" else "CHECK"
            }
            count[status] = (count[status] ?: 0) + 1
            rows.add(listOf(s.roll, s.nameSis, s.formB, s.section, status,
                issues.joinToString("; ").ifBlank { r?.optString("error").orEmpty() }))
        }
        val summary = listOf(listOf("Status", "Students")) + count.map { listOf(it.key, it.value.toString()) }
        return try {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "SIS_SBA_Verification_${Exporter.stamp()}.xlsx")
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/SISHelper")
            }
            val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return false
            c.contentResolver.openOutputStream(uri)?.use {
                Xlsx.write(it, listOf("Students" to rows, "Marks" to marks, "Summary" to summary))
            } ?: return false
            true
        } catch (_: Exception) { false }
    }
}
