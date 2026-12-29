package com.gshabbir.sisassistant

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo

/** Opens SIS > Students > All Students, reads the PDF shown by the viewer and returns it as CSV. */
object StudentList {
    data class Result(val csv: String, val count: Int, val missing: Int, val title: String)

    private const val SIS = "pk.gov.sed.sis"
    private val row = Regex("""^(\d+) (\d+) (.+?) ([mMfF]) (\d{1,2}-\w{3}-\d{2}) ([\d.]+) (\d{1,2}-\w{3}-\d{2}) (?:\(\w\) )?(.+)$""")
    private val withId = Regex("""^(.*?) ?(\d{13}|\d{5}-\d{7}-\d) (.+)$""")
    private val noId = Regex("""^(.*?) ((?:ECE|NURSERY|KATCHI|\d{1,2})\b.*)$""", RegexOption.IGNORE_CASE)

    private fun nodes(s: AccessibilityService): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            out.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        s.windows.mapNotNull { it.root }.filter { it.packageName != "com.android.systemui" }.forEach { walk(it) }
        return out
    }

    private fun click(n: AccessibilityNodeInfo?): Boolean {
        var x = n
        while (x != null && !x.isClickable) x = x.parent
        return x?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun openList(s: AccessibilityService) {
        val launch = s.packageManager.getLaunchIntentForPackage(SIS) ?: error("SIS app is not installed")
        s.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var backs = 0
        repeat(20) {
            Thread.sleep(2000)
            val all = nodes(s)
            val button = all.firstOrNull { it.viewIdResourceName == "$SIS:id/btn_download_student_list" }
            if (button != null) { if (click(button)) return }
            else {
                val tile = all.firstOrNull { it.viewIdResourceName == "$SIS:id/box_heading" && it.text?.toString() == "Students" }
                if (tile != null) click(tile)
                else if (backs++ < 5 && all.any { it.packageName == SIS }) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            }
        }
        error("Could not reach the Students screen in SIS")
    }

    /** Adds every student row found in these lines; returns the list title if present. */
    private fun parse(text: String, rows: MutableMap<Int, List<String>>): String {
        var title = ""
        val lines = text.lines().map { it.trim() }
        for ((i, line) in lines.withIndex()) {
                // A long name wraps onto a second line: join it before parsing.
                var t = line
                if (Regex("""^\d+ \d+ """).containsMatchIn(t) && !row.matches(t)) t = t + " " + (lines.getOrNull(i + 1) ?: "")
                if (t.startsWith("All students of EMIS")) title = t
                val m = row.find(t) ?: continue
                val g = m.groupValues
                val id = withId.find(g[8])
                val other = if (id == null) noId.find(g[8]) else null
                val cls = id?.groupValues?.get(3) ?: other?.groupValues?.get(2) ?: ""
                val father = id?.groupValues?.get(1) ?: other?.groupValues?.get(1) ?: g[8]
                                val b = id?.groupValues?.get(2)?.filter { it.isDigit() } ?: ""
                val formB = if (b.length == 13) b.substring(0, 5) + "-" + b.substring(5, 12) + "-" + b.substring(12) else ""
                rows[g[1].toInt()] = listOf(g[2], g[3], father, formB, cls)
        }
        return title
    }

    @Volatile private var busy = false
    val classes = listOf("ECE", "Nursery", "Katchi") + (1..12).map { it.toString() }
    private fun rank(cls: String): Int {
        val first = cls.trim().split(" ", "-").first()
        return classes.indexOfFirst { it.equals(first, true) }
    }

    /** from/to are positions in [classes]; the full range keeps every row. */
    fun fetch(s: AccessibilityService, from: Int = 0, to: Int = classes.lastIndex): Result {
        synchronized(this) { check(!busy) { "A student list is already being read" }; busy = true }
        try { return read(s, from, to) } finally { busy = false }
    }

    private fun read(s: AccessibilityService, from: Int, to: Int): Result {
        val rows = sortedMapOf<Int, List<String>>()
        var title = ""
        val pdf = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        PdfReceiverActivity.waiting = pdf
        try {
            openList(s)
            var idle = 0
            val deadline = System.currentTimeMillis() + 180_000
            var steps = 0
            while (idle < 5 && steps < 500) {
                if (title.isNotEmpty()) steps++
                val bytes = pdf.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (bytes != null) {
                    // Hidden route: the PDF came straight to this app, nothing is on screen.
                    com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(s.applicationContext)
                    com.tom_roush.pdfbox.pdmodel.PDDocument.load(bytes).use { doc ->
                        val stripper = com.tom_roush.pdfbox.text.PDFTextStripper()
                        stripper.sortByPosition = true
                        title = parse(stripper.getText(doc), rows)
                    }
                    break
                }
                val all = nodes(s).filter { it.packageName != s.packageName }
                // Android's "open with" chooser: dismiss it at once so nothing lingers on screen.
                all.firstOrNull { it.text?.toString() == "SIS list reader" }?.let { click(it); Thread.sleep(500) }
                val once = nodes(s).firstOrNull { it.viewIdResourceName == "android:id/button_once" }
                if (once != null) { click(once); continue }
                // Fallback: another viewer is the default, so read it from the screen.
                val before = rows.size
                var visible = false
                for (n in all) {
                    val found = parse(n.contentDescription?.toString() ?: "", rows)
                    if (found.isNotEmpty()) title = found
                    if (n.contentDescription?.contains("ENRL") == true || found.isNotEmpty()) visible = true
                }
                if (title.isEmpty()) { if (System.currentTimeMillis() > deadline) error("The student PDF did not open. On the tablet, clear the default PDF app (Settings > Apps > PDF viewer > Open by default) and try again"); continue }
                if (!visible) error("The PDF was closed before the list was complete. Send the request again.")
                idle = if (rows.size == before) idle + 1 else 0
                all.firstOrNull { it.packageName != SIS && it.isScrollable }
                    ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
        } finally {
            PdfReceiverActivity.waiting = null
            PdfReceiverActivity.closedAt = System.currentTimeMillis()
        }
        if (rows.isEmpty()) error("No student rows could be read")
        fun q(v: String) = "\"" + v.replace("\"", "\"\"") + "\""
        val missing = rows.lastKey() - rows.size
        if (from > 0 || to < classes.lastIndex) rows.values.removeAll { rank(it[4]) !in from..to }
        if (rows.isEmpty()) error("No students found in the selected classes")
        val head = listOf("Enrl", "Name", "Father", "Bform", "Class")
        val csv = (listOf(head) + rows.values).joinToString("\r\n") { r -> r.joinToString(",") { q(it) } }
        return Result(csv, rows.size, missing, title)
    }
}
