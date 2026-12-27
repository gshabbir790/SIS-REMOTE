package com.gshabbir.sisassistant

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import org.json.JSONObject

/** Read-only check of saved SBA marks (1st and 2nd Term) against the imported SBA files. */
object SbaVerification {
    private fun prefs(c: Context) = c.getSharedPreferences("sba_verification_v1", Context.MODE_PRIVATE)
    fun key(s: Student) = s.formB.ifBlank { "roll-" + s.roll }
    private fun parse(text: String): List<Student> = Table.people(Store.parseCsv(text)).map {
        Student(it.roll, it.name, it.father, it.formB, it.section, it.name, it.father, "", emptyMap())
    }

    private fun file(c: Context) = java.io.File(c.filesDir, "sba_verify_1.csv")

    /** Verification has its own file, so importing it never touches the upload lists. */
    fun importFile(c: Context, bytes: ByteArray): Int {
        val people = Table.people(Table.read(bytes))
        require(people.isNotEmpty()) { "No students with a B-Form or Enrollment number" }
        fun q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
        file(c).writeText("roll,name,father,formb,section\n" + people.joinToString("\n") {
            listOf(it.roll, it.name, it.father, it.formB, it.section).joinToString(",") { x -> q(x) }
        }, Charsets.UTF_8)
        clear(c)
        return people.size
    }

    fun students(c: Context): List<Student> =
        if (file(c).exists()) parse(file(c).readText()) else Store.load(c, "sba1")

    fun get(c: Context, s: Student): JSONObject? = prefs(c).getString(key(s), null)?.let { JSONObject(it) }
    fun save(c: Context, s: Student, r: JSONObject) { prefs(c).edit().putString(key(s), r.toString()).commit() }
    fun clear(c: Context) { prefs(c).edit().clear().commit() }

    private fun num(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()
    private fun pct(got: Double, max: Double) = String.format(java.util.Locale.US, "%.1f%%", got * 100 / max)
    private fun grand(totals: Map<String, Set<String>>) =
        num(totals.values.sumOf { it.firstOrNull()?.toDoubleOrNull() ?: 0.0 })

    fun export(c: Context, out: java.io.OutputStream? = null): Boolean {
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
                totals.map { (name, t) -> "$name (/${t.joinToString()})" } +
                listOf("Total Obtained (/" + grand(totals) + ")", "Percentage", "Saved subjects", "Status"))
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
                fun found(key: String, fallback: String) = fallback.ifBlank { r?.optString(key).orEmpty() }
                var obtained = 0.0; var max = 0.0
                if (sis != null) for (name in sis.keys()) {
                    val (got, total) = sis.getString(name).split("|")
                    obtained += got.toDoubleOrNull() ?: 0.0
                    max += total.replace("/", "").trim().toDoubleOrNull() ?: 0.0
                }
                val any = cells.any { it.isNotBlank() }
                rows.add(listOf(s.roll, found("name", s.nameForm), found("father", s.fatherForm), s.formB,
                    found("class", s.section)) + cells +
                    listOf(if (any) num(obtained) else "", if (any && max > 0) pct(obtained, max) else "",cells.count { it.isNotBlank() }.toString(), status))
            }
            sheets.add(label to rows)
        }
        return try {
            if (out != null) { Xlsx.write(out, sheets); return true }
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
