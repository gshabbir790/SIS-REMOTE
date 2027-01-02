package com.gshabbir.sisassistant

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Student(
    val roll: String, val nameForm: String, val fatherForm: String, val formB: String,
    val section: String, val nameSis: String, val fatherSis: String, val group: String,
    val marks: Map<String, String>
)

object Store {
    private const val FIXED = 8 // first 8 columns: roll..group, then one column per subject

    /**
     * "" = Monthly Test, "sba1" / "sba2" / "sba3" = SBA 1st / 2nd / Final Term,
     * "sba0" = SBA tab open but no term chosen yet (nothing can run).
     */
    @Volatile var scope: String = ""

    private fun isSba(sc: String) = sc.startsWith("sba")
    private fun csvFile(c: Context, sc: String = scope) =
        File(c.filesDir, if (isSba(sc)) "sba.csv" else "students.csv")
    private fun prefs(c: Context) = c.getSharedPreferences("progress", Context.MODE_PRIVATE)
    private fun meta(c: Context) = c.getSharedPreferences("meta", Context.MODE_PRIVATE)
    private fun rec(c: Context) = c.getSharedPreferences("records", Context.MODE_PRIVATE)

    private fun key(formB: String, sc: String = scope) = if (sc.isEmpty()) formB else "$sc:$formB"
    private fun inScope(k: String, sc: String = scope) = if (sc.isEmpty()) !k.contains(':') else k.startsWith("$sc:")

    fun scopeLabel(sc: String = scope): String = when (sc) {
        "" -> "Monthly Test"
        "sba1" -> "SBA - 1st Term"
        "sba2" -> "SBA - 2nd Term"
        "sba3" -> "SBA - Final Term"
        else -> "SBA"
    }

    fun parseCsv(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val sb = StringBuilder()
        var inQuotes = false
        val t = text.removePrefix("\uFEFF")
        var i = 0
        while (i < t.length) {
            val ch = t[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < t.length && t[i + 1] == '"') { sb.append('"'); i++ } else inQuotes = false
                } else sb.append(ch)
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> { row.add(sb.toString()); sb.setLength(0) }
                    '\n' -> { row.add(sb.toString()); sb.setLength(0); rows.add(row); row = ArrayList() }
                    '\r' -> { }
                    else -> sb.append(ch)
                }
            }
            i++
        }
        if (sb.isNotEmpty() || row.isNotEmpty()) { row.add(sb.toString()); rows.add(row) }
        return rows.filter { r -> r.any { it.isNotBlank() } }
    }

    // Separate reference: importing it must never replace the First Term roster.
    fun importSbaSecond(c: Context, text: String): Int {
        if (!Access.can(c, Access.P_IMPORT_SBA)) throw SecurityException("SBA import not allowed")
        val rows = Columns.normalize(parseCsv(text))
        require(rows.size > 1 && rows[0].take(8).map { it.trim() } ==
            listOf("roll", "name_form", "father_form", "form_b", "section", "name_sis", "father_sis", "group")) { "Invalid SBA CSV header" }
        File(c.filesDir, "sba_second.csv").writeText(Columns.toCsv(rows), Charsets.UTF_8)
        return rows.size - 1
    }

    fun secondTerm(c: Context): Map<String, Student> {
        val f = File(c.filesDir, "sba_second.csv")
        if (!f.exists()) return emptyMap()
        val rows = parseCsv(f.readText(Charsets.UTF_8))
        if (rows.size < 2) return emptyMap()
        val head = rows[0].map { it.trim() }
        val students = rows.drop(1).map { r ->
            fun g(i: Int) = r.getOrElse(i) { "" }.trim()
            val marks = linkedMapOf<String, String>()
            for (i in FIXED until head.size) if (head[i].isNotBlank()) marks[head[i]] = normMark(g(i))
            Student(g(0), g(1), g(2), g(3), g(4), g(5), g(6), g(7), marks)
        }.filter { Regex("[0-9]{13}").matches(it.formB) }
        // Ambiguous identities are excluded, not silently resolved to the last row.
        return students.groupBy { it.formB }.filterValues { it.size == 1 }.mapValues { it.value.single() }
    }

    /** Students of the current tab (Monthly Test file or SBA file). */
    fun load(c: Context, sc: String = scope): List<Student> {
        val f = csvFile(c, sc)
        if (!f.exists()) return emptyList()
        val rows = parseCsv(f.readText(Charsets.UTF_8))
        if (rows.size < 2) return emptyList()
        val head = rows[0].map { it.trim() }
        return rows.drop(1).map { r ->
            fun g(i: Int): String = r.getOrElse(i) { "" }.trim()
            val marks = LinkedHashMap<String, String>()
            for (i in FIXED until head.size) {
                if (head[i].isNotBlank()) marks[head[i]] = normMark(g(i))
            }
            Student(g(0), g(1), g(2), g(3).filter { it.isDigit() }, g(4), g(5), g(6), g(7), marks)
        }
    }

    private fun normMark(raw: String): String {
        val t = raw.trim()
        val l = t.lowercase()
        if (l == "a" || l == "ab" || l == "abs" || l == "absent") return "A"
        if (t == "-" || l == "na" || l == "n/a") return ""
        if (Regex("^\\d+\\.0+$").matches(t)) return t.substringBefore('.')
        return t
    }

    /** Numbers for the dashboard cards of one scope. Does not touch the shared [scope] used by a running job. */
    class Overview(
        val total: Int, val processed: Int, val remaining: Int, val successful: Int,
        val alreadyEntered: Int, val failed: Int, val pending: Int
    )

    fun overviewFor(c: Context, sc: String): Overview {
        val total = totalFor(c, isSba(sc))
        var ok = 0
        var fail = 0
        for ((k, v) in prefs(c).all) {
            if (!inScope(k, sc)) continue
            val st = v as? String ?: continue
            if (st.startsWith("OK")) ok++ else if (st.startsWith("FAIL")) fail++
        }
        var same = 0
        for ((k, v) in rec(c).all) {
            if (!inScope(k, sc)) continue
            val parts = (v as? String ?: continue).split("\t")
            if (parts.getOrElse(1) { "" } == "SAME") same++
        }
        // pending = students that have marks in the CSV and have not been processed yet
        var pending = 0
        for (s in load(c, sc)) {
            if (s.marks.values.all { it.isBlank() }) continue
            if (prefs(c).getString(key(s.formB, sc), null) == null) pending++
        }
        val processed = ok + fail
        return Overview(total, processed, maxOf(total - processed, 0), maxOf(ok - same, 0), same, fail, pending)
    }

    /** Saves an imported CSV. sba = true for the SBA file, false for the Monthly Test file. */
    fun importCsv(c: Context, text: String, sba: Boolean): Int {
        // Enforced here so that every route (button, remote transfer) is covered.
        if (!Access.can(c, if (sba) Access.P_IMPORT_SBA else Access.P_IMPORT_MONTHLY))
            throw SecurityException("CSV import is not allowed on this tablet (disabled by the administrator or the device is not authorized)")
        val sc = if (sba) "sba0" else ""
        csvFile(c, sc).writeText(Columns.toCsv(Columns.normalize(parseCsv(text))), Charsets.UTF_8)
        val old = scope
        scope = sc
        val n = load(c).size
        scope = old
        meta(c).edit().putInt(if (sba) "sba_total" else "total", n).apply()
        return n
    }

    fun total(c: Context): Int = meta(c).getInt(if (isSba(scope)) "sba_total" else "total", 0)
    fun totalFor(c: Context, sba: Boolean): Int = meta(c).getInt(if (sba) "sba_total" else "total", 0)

    // progress: formB -> "OK:<sig>" or "FAIL" (kept separately for every scope)
    fun setStatus(c: Context, formB: String, status: String) { prefs(c).edit().putString(key(formB), status).apply() }
    fun status(c: Context, formB: String): String? = prefs(c).getString(key(formB), null)
    fun okCount(c: Context): Int =
        prefs(c).all.entries.count { inScope(it.key) && (it.value as? String)?.startsWith("OK") == true }
    fun failCount(c: Context): Int =
        prefs(c).all.entries.count { inScope(it.key) && (it.value as? String)?.startsWith("FAIL") == true }
    /** Same counters for an explicit scope, without touching the shared [scope] used by a running job. */
    fun okCountFor(c: Context, sc: String): Int =
        prefs(c).all.entries.count { inScope(it.key, sc) && (it.value as? String)?.startsWith("OK") == true }
    fun failCountFor(c: Context, sc: String): Int =
        prefs(c).all.entries.count { inScope(it.key, sc) && (it.value as? String)?.startsWith("FAIL") == true }
    fun resetProgress(c: Context, sc: String) {
        if (!Access.can(c, Access.P_RESET)) return   // not allowed: nothing is changed
        val e = prefs(c).edit()
        for (k in prefs(c).all.keys) if (inScope(k, sc)) e.remove(k)
        e.apply()
        val e2 = rec(c).edit()
        for (k in rec(c).all.keys) if (inScope(k, sc)) e2.remove(k)
        e2.apply()
    }

    /** One record per student: baseline(1 = was already in SIS before the app, 0 = not, ? = unknown) \t kind \t time \t result \t details */
    fun saveRecord(c: Context, formB: String, kind: String, anyPrior: Boolean, result: String, detail: String) {
        val old = rec(c).getString(key(formB), null)?.split("\t")
        var base = old?.getOrNull(0) ?: "?"
        if (base == "?" && kind != "FAIL") base = if (anyPrior) "1" else "0"
        val t = SimpleDateFormat("dd-MM HH:mm", Locale.US).format(Date())
        fun clean(x: String) = x.replace("\t", " ").replace("\n", " ")
        rec(c).edit().putString(key(formB), listOf(base, kind, t, clean(result), clean(detail)).joinToString("\t")).apply()
    }

    fun records(c: Context): Map<String, List<String>> {
        val out = HashMap<String, List<String>>()
        val prefix = if (scope.isEmpty()) "" else "$scope:"
        for ((k, v) in rec(c).all) {
            val sv = v as? String ?: continue
            if (!inScope(k)) continue
            out[k.removePrefix(prefix)] = sv.split("\t")
        }
        return out
    }

    // Monthly Test "Year"/"Month" to select in SIS. Left blank, this follows the device's
    // current date — which breaks right after a calendar year flips (e.g. Jan 2027) because
    // SIS still files the test under the academic session's year (2026), not the new one.
    fun testYearOverride(c: Context): String? = meta(c).getString("test_year_override", null)?.trim()?.takeIf { it.isNotEmpty() }
    fun setTestYearOverride(c: Context, y: String?) { meta(c).edit().putString("test_year_override", y?.trim() ?: "").apply() }
    fun testMonthOverride(c: Context): String? = meta(c).getString("test_month_override", null)?.trim()?.takeIf { it.isNotEmpty() }
    fun setTestMonthOverride(c: Context, m: String?) { meta(c).edit().putString("test_month_override", m?.trim() ?: "").apply() }

    private fun logFile(c: Context) = File(c.filesDir, "run_log.txt")
    fun log(c: Context, msg: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        logFile(c).appendText("$t $msg\n")
    }
    fun readLog(c: Context): String = if (logFile(c).exists()) logFile(c).readText() else "(log is empty)"
}
