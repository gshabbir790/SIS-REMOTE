package com.gshabbir.sisassistant

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import org.json.JSONObject

/** Read-only check of saved SBA marks (1st and 2nd Term) against the imported SBA files. */
object SbaVerification {
    private fun prefs(c: Context) = c.getSharedPreferences("sba_verification_v1", Context.MODE_PRIVATE)
    fun key(s: Student) = s.formB.ifBlank { "roll-" + s.roll }
    /** One student list for both terms. Columns are found by name; marks columns are not needed. */
    private fun parse(text: String): List<Student> {
        val rows = Store.parseCsv(text)
        if (rows.size < 2) return emptyList()
        val head = rows[0].map { it.replace("\uFEFF", "").trim().lowercase().replace(Regex("[^a-z]"), "") }
        fun col(vararg names: String) = head.indexOfFirst { it in names }
        val roll = col("roll", "rollno", "enrollment", "enrollmentno", "enrolment")
        val formB = col("formb", "bform", "formbno", "bformno")
        val name = col("nameform", "name", "studentname", "namesis")
        require(roll >= 0 || formB >= 0) { "CSV needs a form_b or roll (enrollment) column" }
        require(name >= 0) { "CSV needs a student name column" }
        val father = col("fatherform", "fathername", "father", "fathersis")
        val section = col("section", "class")
        return rows.drop(1).map { r ->
            fun g(i: Int) = r.getOrElse(i) { "" }.trim()
            Student(g(roll), g(name), g(father), g(formB).filter { it.isDigit() }, g(section), g(name), g(father), "", emptyMap())
        }.filter { it.formB.isNotBlank() || it.roll.isNotBlank() }
    }

    private fun file(c: Context) = java.io.File(c.filesDir, "sba_verify_1.csv")

    /** Verification has its own file, so importing it never touches the upload lists. */
    fun importFile(c: Context, text: String): Int {
        val n = parse(text).size
        require(n > 0) { "No students in file" }
        file(c).writeText(text, Charsets.UTF_8)
        clear(c)
        return n
    }

    fun students(c: Context): List<Student> =
        if (file(c).exists()) parse(file(c).readText()) else Store.load(c, "sba1")

    fun get(c: Context, s: Student): JSONObject? = prefs(c).getString(key(s), null)?.let { JSONObject(it) }
    fun save(c: Context, s: Student, r: JSONObject) { prefs(c).edit().putString(key(s), r.toString()).commit() }
    fun clear(c: Context) { prefs(c).edit().clear().commit() }

    fun export(c: Context): Boolean {
        if (!Access.can(c, Access.P_SAVE_REPORT)) return false
        val all = students(c)
        val sheets = mutableListOf<Pair<String, List<List<String>>>>()
        for ((term, label) in listOf("1st" to "Term 1", "2nd" to "Term 2")) {
            val totals = linkedMapOf<String, LinkedHashSet<String>>()
            for (s in all) get(c, s)?.optJSONObject(term)?.let { sis ->
                for (name in sis.keys()) totals.getOrPut(name) { linkedSetOf() }
                    .add(sis.getString(name).substringAfter("|").replace("/", "").trim())
            }
            val rows = mutableListOf(listOf("Roll / Enrollment", "Student", "Father Name", "B-Form", "Class / Section") +
                totals.map { (name, t) -> "$name (/${t.joinToString()})" } + listOf("Saved subjects", "Status"))
            for (s in all) {
                val r = get(c, s)
                val sis = r?.optJSONObject(term)
                val cells = totals.keys.map { sis?.optString(it).orEmpty().substringBefore("|") }
                val status = when {
                    sis == null -> r?.let { it.optString("status") + " - " + it.optString("error") } ?: "NOT PROCESSED"
                    sis.length() == 0 -> "NO RESULT FIELDS"
                    else -> {
                        val empty = sis.keys().asSequence().count { sis.getString(it).substringBefore("|").isBlank() }
                        if (empty == 0) "ALL SAVED" else if (empty == sis.length()) "NOT SAVED" else "PARTLY SAVED"
                    }
                }
                rows.add(listOf(s.roll, s.nameForm, s.fatherForm, s.formB, s.section) + cells +
                    listOf(cells.count { it.isNotBlank() }.toString(), status))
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
