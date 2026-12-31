package com.gshabbir.sisassistant

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import java.util.Date

/** Reads the whole screen of any app by scrolling it. It only scrolls, never clicks. */
object FullDump {
    @Volatile private var busy = false
    private const val MAX_STEPS = 150

    private fun roots(s: AccessibilityService): List<AccessibilityNodeInfo> {
        val r = s.windows.mapNotNull { it.root }.filter { it.packageName?.toString() != s.packageName }
        return r.ifEmpty { listOfNotNull(s.rootInActiveWindow) }
    }

    private fun all(n: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        out.add(n)
        if (depth < 60) for (i in 0 until n.childCount) n.getChild(i)?.let { all(it, out, depth + 1) }
    }

    private fun nodes(n: AccessibilityNodeInfo) = ArrayList<AccessibilityNodeInfo>().also { all(n, it) }
    private fun screen(s: AccessibilityService) = roots(s).flatMap { nodes(it) }
    private fun label(n: AccessibilityNodeInfo) =
        (n.text?.toString()?.takeIf { it.isNotBlank() } ?: n.contentDescription?.toString() ?: "").trim()
    private fun isList(n: AccessibilityNodeInfo) =
        n.className?.toString()?.let { "RecyclerView" in it || "ListView" in it || "GridView" in it } == true
    private fun vertical(n: AccessibilityNodeInfo): Boolean {
        val c = n.className?.toString() ?: ""
        return n.isScrollable && listOf("Spinner", "Horizontal", "ViewPager").none { it in c }
    }
    private fun height(n: AccessibilityNodeInfo) = Rect().also { n.getBoundsInScreen(it) }.height()
    private fun key(n: AccessibilityNodeInfo) = "${n.className}/${n.viewIdResourceName}"

    /** Adds page to total, skipping the part that overlaps the previous page. */
    private fun merge(total: MutableList<String>, page: List<String>) {
        if (java.util.Collections.indexOfSubList(total, page) >= 0) return
        var k = minOf(total.size, page.size)
        while (k > 0 && total.takeLast(k) != page.take(k)) k--
        total.addAll(page.drop(k))
    }

    private class Data {
        val header = LinkedHashSet<String>()
        val lists = LinkedHashMap<String, MutableList<String>>()
    }

    private fun read(s: AccessibilityService, d: Data) {
        val seen = HashSet<AccessibilityNodeInfo>()
        val all = screen(s)
        for (list in all.filter { isList(it) }) {
            val rows = (0 until list.childCount).mapNotNull { list.getChild(it) }
            val full = rows.maxOfOrNull { height(it) } ?: continue
            val page = ArrayList<String>()
            for (row in rows) {
                val inside = nodes(row)
                seen.addAll(inside)
                // half-hidden edge rows are read fully on the next step
                if (height(row) < full * 0.6) continue
                val text = inside.map { label(it) }.filter { it.isNotEmpty() }.joinToString(" | ")
                if (text.isNotEmpty()) page.add(text)
            }
            merge(d.lists.getOrPut(key(list)) { ArrayList() }, page)
        }
        for (n in all) {
            val t = label(n)
            if (t.isNotEmpty() && n !in seen) d.header.add("${n.viewIdResourceName?.substringAfter('/') ?: "-"} = $t")
        }
    }

    private fun scroll(s: AccessibilityService, id: String, action: AccessibilityAction): Boolean {
        val n = screen(s).firstOrNull { vertical(it) && key(it) == id } ?: return false
        val ok = n.performAction(action.id)
        if (ok) Thread.sleep(500)
        return ok
    }

    private fun toTop(s: AccessibilityService, id: String) {
        var i = 0
        while (i++ < MAX_STEPS && scroll(s, id, AccessibilityAction.ACTION_SCROLL_BACKWARD)) Unit
    }

    fun run(s: AccessibilityService, say: (String) -> Unit) {
        synchronized(this) { if (busy) return; busy = true }
        Thread {
            try {
                val d = Data()
                var complete = true
                say("Full dump: please do not touch the screen")
                val ids = screen(s).filter { vertical(it) }.map { key(it) }.distinct()
                ids.forEach { toTop(s, it) }
                read(s, d)
                for (id in ids) {
                    var steps = 0
                    var same = 0
                    var last = ""
                    while (same < 2 && scroll(s, id, AccessibilityAction.ACTION_SCROLL_FORWARD)) {
                        read(s, d)
                        val now = screen(s).joinToString { label(it) }
                        if (now == last) same++ else same = 0
                        last = now
                        if (++steps >= MAX_STEPS) { complete = false; break }
                    }
                    toTop(s, id)
                }
                val count = d.lists.values.sumOf { it.size }
                val out = StringBuilder("time=${Date()}\nrows=$count complete=$complete\n\n=== fields\n")
                d.header.forEach { out.appendLine(it) }
                d.lists.forEach { (name, rows) ->
                    out.appendLine("\n=== list $name (${rows.size})")
                    rows.forEach { out.appendLine(it) }
                }
                out.append(analyse(d.header, d.lists.values.flatten()))
                val name = "sis_dump_" + Exporter.stamp() + ".txt"
                val saved = Exporter.saveText(s, out.toString(), name)
                say(if (saved) "$count rows saved: Downloads/SISHelper/$name" else "Could not save the file")
            } catch (e: Exception) {
                say("Dump error: " + e.message)
            } finally {
                busy = false
            }
        }.start()
    }

    /** NSB check: starting + receipts - expenses should equal the current total. */
    private fun analyse(header: Set<String>, rows: List<String>): String {
        fun value(id: String) = header.firstOrNull { it.startsWith("$id = ") }
            ?.substringAfter(" = ")?.replace(",", "")?.toLongOrNull()
        val startBank = value("startingBankBalanceTextView") ?: return ""
        val bank = value("currentBankBalanceTextView") ?: return ""
        val start = startBank + (value("startingPettyCashTextView") ?: 0)
        val current = bank + (value("currentPettyCashTextView") ?: 0)
        var receipts = 0L
        var expenses = 0L
        val date = Regex("\\d{1,2}-[A-Za-z]{3}-\\d{2}.*")
        for (row in rows) {
            val p = row.split(" | ")
            if (p.size < 3 || !date.matches(p[0])) continue
            val amount = p[2].replace(",", "").toLongOrNull() ?: continue
            val what = p[1].lowercase()
            if ("petty" in what && "bank" in what) continue
            if ("receipt" in what || "profit" in what) receipts += amount else expenses += amount
        }
        val expected = start + receipts - expenses
        return "\n=== NSB check\nstarting=$start receipts=$receipts expenses=$expenses\n" +
            "expected=$expected displayed=$current difference=${current - expected}\n"
    }
}
