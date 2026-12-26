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
        val all = students(c)
        val sheets = mutableListOf<Pair<String, List<List<String>>>>()
        for ((term, label) in listOf("1st" to "1st Term", "2nd" to "2nd Term")) {
            // Subject columns come from what SIS showed, not from the imported file.
            val subjects = linkedSetOf<String>()
            for (s in all) get(c, s)?.optJSONObject(term)?.keys()?.forEach { subjects.add(it) }
            val rows = mutableListOf(listOf("Roll / Enrollment", "Student", "Father Name", "B-Form", "Section") +
                subjects + listOf("Status", "Remarks"))
            for (s in all) {
                val r = get(c, s)
                val sis = r?.optJSONObject(term)
                val file = if (term == "1st") s.marks else second[s.formB]?.marks.orEmpty()
                val issues = mutableListOf<String>()
                val cells = subjects.map { name ->
                    val got = sis?.optString(name).orEmpty().substringBefore("|")
                    val want = file.entries.firstOrNull { it.key.equals(name, true) }?.value.orEmpty()
                    if (sis?.has(name) == true) {
                        if (got.isBlank()) issues.add("$name not saved")
                        else if (want.isNotBlank() && !same(got, want)) issues.add("$name differs (file $want)")
                    }
                    got
                }
                val status = if (sis == null) r?.optString("status") ?: "NOT PROCESSED"
                    else if (issues.isEmpty()) "VERIFIED" else "CHECK"
                rows.add(listOf(s.roll, s.nameSis.ifBlank { s.nameForm }, s.fatherSis.ifBlank { s.fatherForm },
                    s.formB, s.section) + cells + listOf(status, issues.joinToString("; ").ifBlank { r?.optString("error").orEmpty() }))
            }
            sheets.add(label to rows)
        }
        return try {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "SIS_SBA_Verification_${Exporter.stamp()}.xlsx")
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/SISHelper")
            }
            val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return false
            c.contentResolver.openOutputStream(uri)?.use {
                Xlsx.write(it, sheets)
            } ?: return false
            true
        } catch (_: Exception) { false }
    }
}
