package com.gshabbir.sisassistant

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Receives anonymised progress from a remotely started run. Callbacks arrive on the runner thread.
 * No student name, roll number, Form-B number or mark is ever passed through this interface:
 * only counts, the 1-based CSV row position and a short outcome code.
 */
interface RunListener {
    fun onStarted(total: Int)
    fun onStudent(row: Int, total: Int, processed: Int, ok: Int, failed: Int, skipped: Int, code: String)
    fun onFinished(summary: RunSummary)
    /** Real workflow step the Runner is in for the student at CSV row [row] (1-based). */
    fun onStage(row: Int, stage: String) {}
    fun onPaused() {}
    fun onResumed() {}
}

/**
 * status = completed | stopped (a person asked for it) | interrupted (the device could not continue:
 * screen locked, Accessibility turned off) | failed (safety stop, repeated student failures, internal error).
 */
data class RunSummary(
    val status: String, val total: Int, val processed: Int, val ok: Int, val failed: Int, val skipped: Int,
    val reasons: Map<String, Int>, val failedRows: List<Int>, val error: String?,
    /** Why the run ended early: remote_stop, local_stop, device_locked, accessibility_off, screen_locked, safety_stop, consecutive_failures, exception. */
    val interruptReason: String? = null
)

/** What the tablet's Live Progress screen shows. Real values from the running (or last) job. */
data class LiveState(
    val dry: Boolean, val label: String, val total: Int, val processed: Int, val ok: Int, val same: Int,
    val failed: Int, val skipped: Int, val row: Int, val name: String, val roll: String, val stage: String,
    val paused: Boolean, val startedAt: Long, val updatedAt: Long, val finished: Boolean, val status: String
)

/** Automation: finds each student in the SIS app by Form-B and enters Monthly Test or SBA marks. */
class Runner(private val svc: HelperService) {
    @Volatile var stopFlag = false
    @Volatile var running = false

    // per-student bookkeeping for the report
    private var nNew = 0
    private var nUpd = 0
    private var anyPrior = false
    private val detail = StringBuilder()
    private var curTab = 1          // 1 = Monthly Test, 2 = SBA
    private var curTerm = 0         // SBA: 1 = 1st, 2 = 2nd, 3 = Final Term
    private var overwrite = false   // SBA: allow changing an existing different value
    // Remote runs with Overwrite OFF: Monthly Test must also refuse to change an existing value
    // (the local panel keeps its original behaviour because this stays false there).
    private var strictNoOverwrite = false

    /** Slow internet: wait up to this long for a whole screen, but continue the moment it is ready. */
    private val slowScreenMs = 30_000L

    // ---- live stage reporting and pause/resume ----
    @Volatile private var listenerRef: RunListener? = null
    @Volatile var live: LiveState? = null
        private set
    @Volatile private var curRow = 0
    @Volatile private var pauseRequested = false
    @Volatile var paused = false
        private set

    private fun stage(code: String) {
        live = live?.copy(stage = code, row = curRow, updatedAt = System.currentTimeMillis())
        try { listenerRef?.onStage(curRow, code) } catch (_: Exception) { }
    }

    /** Pause takes effect between students: the student being processed always finishes first. */
    fun requestPause() { pauseRequested = true }
    fun resumeRun() { pauseRequested = false }

    private val ctx: Context get() = svc.applicationContext
    private val pkg = "pk.gov.sed.sis"
    private fun vid(n: String) = "$pkg:id/$n"

    class Row(val name: String, val marks: AccessibilityNodeInfo?, val total: Int, val status: AccessibilityNodeInfo?)

    private fun AccessibilityNodeInfo.t(): String = text?.toString()?.trim() ?: ""

    // ---------- screen helpers ----------
    private fun roots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        for (w in svc.windows) {
            val r = w.root ?: continue
            if (r.packageName?.toString() == pkg) out.add(r)
        }
        if (out.isEmpty()) {
            val r = svc.rootInActiveWindow
            if (r != null && r.packageName?.toString() == pkg) out.add(r)
        }
        return out
    }

    private fun byId(name: String): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        for (r in roots()) {
            val l = r.findAccessibilityNodeInfosByViewId(vid(name))
            if (l != null) out.addAll(l)
        }
        return out
    }

    private fun dfs(n: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        out.add(n)
        for (i in 0 until n.childCount) {
            val c = n.getChild(i)
            if (c != null) dfs(c, out)
        }
    }

    private fun all(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        for (r in roots()) dfs(r, out)
        return out
    }

    private fun click(n: AccessibilityNodeInfo): Boolean {
        // Try every clickable node in the ancestry. Some SIS controls expose a
        // clickable child whose ACTION_CLICK returns false while the parent works.
        var c: AccessibilityNodeInfo? = n
        while (c != null) {
            if (c.isClickable && c.isEnabled) {
                try {
                    if (c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                } catch (_: Exception) { }
            }
            c = c.parent
        }
        return false
    }

    private fun setText(n: AccessibilityNodeInfo, s: String): Boolean {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val b = Bundle()
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
        val ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
        Thread.sleep(250)
        n.refresh()
        return ok && n.t() == s
    }

    private fun <T : Any> waitFor(ms: Long, f: () -> T?): T? {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (stopFlag) return null
            val v = try { f() } catch (e: Exception) { null }
            if (v != null) return v
            Thread.sleep(100)
        }
        return null
    }

    // ---- automatic navigation: SIS app > Students > Search Students ----
    // Elements come from real SIS dumps: the home GridView holds clickable "rl_griditem" tiles whose
    // "box_heading" text is "Students"; the Students screen has a "Search Students" RadioButton.
    private fun sisInForeground() = roots().isNotEmpty()

    private fun studentsTile(): AccessibilityNodeInfo? =
        byId("box_heading").firstOrNull { it.t() == "Students" && it.isVisibleToUser }

    private fun searchTab(): AccessibilityNodeInfo? = all().firstOrNull {
        it.className?.toString()?.endsWith("RadioButton") == true && it.t() == "Search Students"
    }

    private fun sisScreen(): String = when {
        onSearch() -> "search"
        studentsTile() != null -> "home"
        searchTab() != null -> "students"
        else -> "unknown"
    }

    private fun launchSis(): String? {
        val intent = svc.packageManager.getLaunchIntentForPackage(pkg)
            ?: return "The SIS app ($pkg) is not installed on this tablet"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            svc.startActivity(intent)
            null
        } catch (e: Exception) {
            "Android did not allow opening the SIS app (${e.javaClass.simpleName}). Open it once and start again."
        }
    }

    /**
     * Brings the Search Students screen up. Does nothing when it is already showing. Returns null on
     * success (or when a stop was requested), otherwise the reason it could not be reached.
     * A screen that is not recognised is given time to load before Back is ever pressed.
     */
    private fun openSisToSearch(readOnly: Boolean = false): String? {
        val deadline = System.currentTimeMillis() + 90_000L
        var launches = 0
        var backs = 0
        while (System.currentTimeMillis() < deadline) {
            if (stopFlag) return null
            if (!sisInForeground()) {
                if (launches >= 3) return "The SIS app could not be brought to the front. Open it once and start again."
                launches++
                val err = launchSis()
                if (err != null) return err
                waitFor(12000) { if (sisInForeground()) true else null }
                continue
            }
            // "Unable to connect" can cover any screen, also during a read-only run.
            if (clearNetworkError()) { Thread.sleep(3000); continue }
            if (!readOnly && dismissDialog()) continue
            val screen = waitFor(6000) { val sc = sisScreen(); if (sc != "unknown") sc else null } ?: "unknown"
            if (stopFlag) return null
            when (screen) {
                "search" -> return null
                "home" -> {
                    studentsTile()?.let { click(it) }
                    waitFor(6000) { if (sisScreen() != "home") true else null }
                }
                "students" -> if (ensureSearch(readOnly)) return null
                else -> {
                    if (clearNetworkError()) { Thread.sleep(3000); continue }
                    // A student's profile or result was left open: go Back (never Submit), then carry on.
                    val studentOpen = listOf("etTermOneObtain", "etTermTwoObtain", "btn_result", "btn_monthly_test", "monthly_save")
                        .any { byId(it).isNotEmpty() }
                    if (readOnly && studentOpen && backs < 6) {
                        backs++
                        svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        Thread.sleep(1200)
                        val msg = byId("content_text").firstOrNull()?.t().orEmpty()
                        if (listOf("close the form", "without updating", "without saving", "discard").any { msg.contains(it, true) }) {
                            byId("confirm_button").firstOrNull()?.let { click(it) }
                            Thread.sleep(900)
                        }
                        continue
                    }
                    // A run that stopped earlier can leave SIS on a profile or result screen.
                    if (readOnly && listOf("btn_result", "etTermOneObtain", "tvTermOneTotal", "monthly_subject_name")
                            .any { byId(it).isNotEmpty() }) {
                        if (!closeDryRunAndReturnToSearch()) return "Close the open student form in SIS and start again"
                        continue
                    }
                    if (readOnly) return "Unrecognized SIS screen; open SIS home or Students and retry"
                    if (backs >= 6) return "Could not reach Students > Search Students. The SIS app may be on a screen that needs you (for example a login)."
                    backs++
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    Thread.sleep(900)
                }
            }
        }
        return "Timed out while opening Students > Search Students"
    }

    private fun onSearch() = byId("btn_search").any { it.isVisibleToUser } &&
        byId("et_form_b").any { it.isVisibleToUser }
    private fun onUpdate() = byId("btn_monthly_test").isNotEmpty()
    private fun onMonthly() = byId("monthly_save").isNotEmpty()

    /** Exit a Dry Run form without ever touching Submit/Save. */
    private fun closeDryRunAndReturnToSearch(): Boolean {
        repeat(4) {
            if (onSearch()) return true
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            val dialog = waitFor(1800) {
                val button = byId("confirm_button").firstOrNull()
                if (button != null) button else null
            }
            if (dialog != null) {
                val msg = byId("content_text").firstOrNull()?.t().orEmpty()
                val safeDiscard = msg.contains("close the form", true) ||
                    msg.contains("without updating", true) ||
                    msg.contains("discard", true)
                if (!safeDiscard) {
                    Store.log(ctx, "  DRY SAFETY STOP: unexpected dialog; not tapping any button: $msg")
                    return false
                }
                click(dialog)
                Thread.sleep(700)
            } else {
                Thread.sleep(500)
            }
        }
        return onSearch()
    }

    // ---------- name matching ----------
    private fun norm(s: String): String =
        s.uppercase().replace(Regex("[^A-Z ]"), "")
            .replace(Regex("\\b(MUHAMMAD|MOHAMMAD|MUHAMNAD|MD|M)\\b"), "M")
            .split(" ").filter { it.isNotEmpty() }.sorted().joinToString(" ")

    private fun lev(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + (if (a[i - 1] == b[j - 1]) 0 else 1))
                prev = tmp
            }
        }
        return dp[b.length]
    }

    private fun sim(a: String, b: String): Double {
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() && y.isEmpty()) return 1.0
        return 1.0 - lev(x, y).toDouble() / maxOf(x.length, y.length)
    }

    private fun keyFor(name: String): String? {
        val n = name.lowercase()
        return when {
            n.startsWith("math") -> "Mathematics"
            n.contains("pak") -> "PakStudies"
            n.startsWith("phys") -> "Physics"
            n.startsWith("chem") -> "Chemistry"
            n.startsWith("bio") -> "Biology"
            n.startsWith("comp") -> "ComputerScience"
            n.startsWith("eng") -> "English"
            n.startsWith("urdu") -> "Urdu"
            n.startsWith("isl") -> "Islamiat"
            n.contains("tarjum") || n.contains("quran") -> "Tarjuma"
            else -> null
        }
    }

    private fun wantYear(): String = Store.testYearOverride(ctx) ?: Calendar.getInstance().get(Calendar.YEAR).toString()
    private fun wantMonth(): String = Store.testMonthOverride(ctx) ?: SimpleDateFormat("MMMM", Locale.ENGLISH).format(Date())

    // ---------- navigation ----------
    /** Dismisses SIS's "close the form without updating?" dialog. Returns true if something was dismissed. */
    private fun dismissDialog(): Boolean {
        val confirm = byId("confirm_button").firstOrNull()
        if (confirm != null) {
            val msg = byId("content_text").firstOrNull()?.t() ?: ""
            if (msg.contains("close the form", ignoreCase = true)) {
                click(confirm)
                Thread.sleep(600)
                return true
            }
            Store.log(ctx, "  unknown dialog: $msg")
            return false
        }
        val b = all().firstOrNull { it.viewIdResourceName == "android:id/button1" }
        if (b != null) { click(b); Thread.sleep(400); return true }
        return false
    }

    private fun ensureSearch(readOnly: Boolean = false): Boolean {
        for (attempt in 0 until 8) {
            if (stopFlag) return false
            if (onSearch()) return true
            if (!readOnly && dismissDialog()) continue
            val tab = all().firstOrNull {
                it.className?.toString()?.endsWith("RadioButton") == true && it.t() == "Search Students"
            }
            if (tab != null) {
                click(tab)
                if (waitFor(2500) { if (onSearch()) true else null } != null) return true
                val hdr = byId("rl_search_student").firstOrNull()
                if (hdr != null) {
                    click(hdr)
                    if (waitFor(2000) { if (onSearch()) true else null } != null) return true
                }
            } else {
                if (readOnly) return false
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                Thread.sleep(900)
            }
        }
        return false
    }

    private fun collectNodeTexts(node: AccessibilityNodeInfo, out: MutableList<String>) {
        val value = node.t()
        if (value.isNotBlank()) out.add(value)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectNodeTexts(child, out)
        }
    }

    /**
     * SIS search-result rows are not guaranteed to expose Name/Section as the
     * second and third direct children. Some app versions wrap those fields in
     * nested layouts. Search the complete row subtree and prefer an exact
     * Form-B match; use name + section only as a fallback.
     */
    private fun findRow(expName: String, section: String, formB: String): AccessibilityNodeInfo? {
        val rv = byId("rv_students").firstOrNull() ?: return null
        val wantedB = formB.filter { it.isDigit() }
        var bestRow: AccessibilityNodeInfo? = null
        var bestScore = 0.0

        for (i in 0 until rv.childCount) {
            val row = rv.getChild(i) ?: continue
            val texts = ArrayList<String>()
            collectNodeTexts(row, texts)
            if (texts.isEmpty()) continue

            val rowB = texts.map { it.filter { ch -> ch.isDigit() } }
                .firstOrNull { it.length >= 10 && it == wantedB }
            if (wantedB.isNotEmpty() && rowB == wantedB) return row

            val nameScore = if (expName.isBlank()) 0.0 else
                texts.maxOfOrNull { sim(it, expName) } ?: 0.0
            // SIS Search Students shows the class cell as a bare value (e.g. "1"),
            // while imported CSV data may label it as "Class 1". Compare the
            // class number as well as the original text so this harmless label
            // difference does not reject an otherwise exact student-name match.
            val wantedClassDigits = section.filter { it.isDigit() }
            val sectionOk = section.isBlank() || texts.any { cell ->
                val value = cell.trim()
                value.equals(section.trim(), ignoreCase = true) ||
                    value.contains(section.trim(), ignoreCase = true) ||
                    (wantedClassDigits.isNotEmpty() &&
                        value.filter { it.isDigit() } == wantedClassDigits)
            }

            // Name matching is used only when the result row does not expose
            // Form-B. Keep a conservative threshold to avoid opening another student.
            if (sectionOk && nameScore >= 0.78 && nameScore > bestScore) {
                bestScore = nameScore
                bestRow = row
            }
        }
        return bestRow
    }

    // ---------- Monthly Test ----------
    private fun readRows(): List<Row> {
        val root = roots().firstOrNull {
            it.findAccessibilityNodeInfosByViewId(vid("monthly_subject_name"))?.isNotEmpty() == true
        } ?: return emptyList()
        val nodes = ArrayList<AccessibilityNodeInfo>()
        dfs(root, nodes)
        val rows = ArrayList<Row>()
        var name: String? = null
        var marks: AccessibilityNodeInfo? = null
        var total = 0
        for (n in nodes) {
            val id = n.viewIdResourceName
            if (id == vid("monthly_subject_name")) {
                name = n.t(); marks = null; total = 0
            } else if (id == vid("monthly_subject_marks")) {
                if (name != null) marks = n
            } else if (id == vid("monthly_subject_total")) {
                if (name != null) total = n.t().filter { it.isDigit() }.toIntOrNull() ?: 0
            } else if (id == "android:id/text1") {
                if (name != null && marks != null) {
                    rows.add(Row(name, marks, total, n))
                    name = null; marks = null
                }
            }
        }
        return rows
    }

    private fun selectStatus(r: Row, target: String): Boolean {
        val st = r.status ?: return false
        click(st)
        val item = waitFor(3000) {
            all().firstOrNull {
                it.isClickable && it.viewIdResourceName == "android:id/text1" && it.t() == target
            }
        } ?: return false
        click(item)
        Thread.sleep(400)
        return true
    }

    private fun process(s: Student, dry: Boolean): String {
        val expName = s.nameSis.ifBlank { s.nameForm }
        nNew = 0; nUpd = 0; anyPrior = false; detail.setLength(0)
        svc.note("${s.roll} $expName\nsearch")
        stage("search_screen")
        if (!ensureSearch()) return "FAIL: Search screen not found"
        stage("searching")
        val fb = byId("et_form_b").firstOrNull() ?: return "FAIL: Form-B field not found"
        if (!setText(fb, s.formB)) return "FAIL: could not type Form-B"
        val sb = byId("btn_search").firstOrNull() ?: return "FAIL: Search button not found"
        click(sb)
        stage("opening_record")
        val row = waitFor(9000) { findRow(expName, s.section, s.formB) } ?: return "FAIL: Student not found in search"
        click(row)

        // Monthly Test and SBA do not necessarily expose the same profile
        // controls. Monthly Test confirms its profile with btn_monthly_test;
        // SBA must confirm the profile through its Result tab control.
        var profileReady = waitFor(slowScreenMs) {
            val ready = if (curTab == 2) byId("btn_result").isNotEmpty() else onUpdate()
            if (ready) true else null
        }
        // Some profiles open scrolled, leaving the Result button off screen.
        if (profileReady == null && curTab == 2) {
            for (i in 0 until 6) {
                if (!scrollPage(i >= 3)) continue
                Thread.sleep(600)
                if (byId("btn_result").isNotEmpty()) { profileReady = true; break }
            }
        }
        if (profileReady == null) {
            return if (curTab == 2) "FAIL: Student profile/Result tab did not open"
                   else "FAIL: Update page did not open"
        }
        Thread.sleep(600)

        stage("verifying_identity")
        var result: String
        waitFor(slowScreenMs) { if (byId("et_student_name").firstOrNull()?.t().orEmpty().isNotBlank() &&
            byId("et_form_b").firstOrNull()?.t().orEmpty().count { it.isDigit() } == 13) true else null }
        val shownName = byId("et_student_name").firstOrNull()?.t() ?: ""
        val shownFb = (byId("et_form_b").firstOrNull()?.t() ?: "").filter { it.isDigit() }
        result = when {
            dualTerm && curTab == 2 && (shownFb.length != 13 || shownName.isBlank()) -> "FAIL: Profile identity not verified"
            expName.isNotBlank() && shownName.isNotBlank() && sim(shownName, expName) < 0.8 ->
                "FAIL: Name mismatch ($shownName)"
            shownFb.isNotEmpty() && shownFb != s.formB.filter { it.isDigit() } ->
                "FAIL: Form-B mismatch ($shownFb)"
            else -> if (curTab == 2 && dualTerm) fillSbaDual(s, expName, dry) else if (curTab == 2) fillSba(s, expName, curTerm, dry) else fillMonthly(s, expName, dry)
        }
        if ((dry || (dualTerm && !result.startsWith("OK:"))) && curTab == 2) {
            stage("returning")
            val safelyClosed = closeDryRunAndReturnToSearch()
            if (!safelyClosed) return "$result | SAFETY STOP: could not confirm return to Search; remaining students halted"
        }
        return result
    }

    // ---------- Monthly Test Year / Month dropdowns ----------
    private val yearRe = Regex("20\\d\\d")
    private val monthNames = listOf("January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December")

    private fun selectorText(match: (String) -> Boolean): AccessibilityNodeInfo? =
        all().firstOrNull { it.viewIdResourceName == "android:id/text1" && match(it.t()) }

    /** Opens the dropdown if it does not already show [want], then taps [want]. */
    private fun pickPeriod(want: String, isThisSelector: (String) -> Boolean): Boolean {
        val shown = waitFor(slowScreenMs) { selectorText(isThisSelector) } ?: return false
        if (shown.t() == want) return true
        if (!click(shown)) return false
        var listOpen = false
        val item = waitFor(5000) {
            all().firstOrNull { n ->
                var p = n.parent
                while (p != null && p.className?.toString()?.endsWith("ListView") != true) p = p.parent
                if (p != null) listOpen = true
                p != null && n.t() == want
            }
        }
        if (item == null || !click(item)) {
            if (listOpen) svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            Thread.sleep(500)
            return false
        }
        // SIS reloads months and subjects after a change.
        Thread.sleep(2000)
        return waitFor(slowScreenMs) { selectorText { it == want } } != null
    }

    /** Selects the wanted Year first (the month list depends on it), then the Month. Null means OK. */
    private fun selectPeriod(): String? {
        if (!pickPeriod(wantYear()) { yearRe.matches(it) }) return "Year ${wantYear()} could not be selected"
        if (!pickPeriod(wantMonth()) { it in monthNames }) return "Month ${wantMonth()} could not be selected"
        return null
    }

    /** Enters marks in the Monthly Test tab. */
    private fun fillMonthly(s: Student, expName: String, dry: Boolean): String {
        svc.note("${s.roll} $expName\nmonthly test")
        stage("selecting_month")
        val mt = byId("btn_monthly_test").firstOrNull() ?: return "FAIL: Monthly Test tab not found"
        click(mt)
        // Slow internet: wait for the whole Monthly Test screen, but go on the instant it is ready.
        stage("waiting_screen")
        if (waitFor(slowScreenMs) { if (onMonthly()) true else null } == null) return "FAIL: Monthly Test did not open"
        selectPeriod()?.let { return "FAIL: Year/Month: $it" }
        // The subject rows load after the year/month lists: wait until they are present and no longer changing.
        val count = waitFor(slowScreenMs) {
            val a = readRows().size
            if (a > 0) {
                Thread.sleep(150)
                if (readRows().size == a) a else null
            } else null
        } ?: 0
        stage("marks")
        if (count == 0) return "FAIL: No subjects found"
        var changed = 0
        var same = 0
        var blanks = 0
        for (i in 0 until count) {
            if (stopFlag) return "STOP"
            val r = readRows().getOrNull(i) ?: return "FAIL: Subject row $i not found"
            val key = keyFor(r.name)
            if (key == null) {
                Store.log(ctx, "  unknown subject '${r.name}'")
                blanks++
                continue
            }
            val cur = r.status?.t() ?: ""
            val prior = cur == "P" || cur == "A"
            if (prior) anyPrior = true
            val before = if (cur == "A") "A" else if (cur == "P") (r.marks?.t() ?: "") else "-"
            val v = (s.marks[key] ?: "").trim()
            if (v.isEmpty()) { blanks++; continue }
            if (strictNoOverwrite && prior) {
                val isAbsent = v.equals("A", ignoreCase = true)
                val unchanged = if (isAbsent) cur == "A" else (cur == "P" && (r.marks?.t() ?: "") == v)
                if (!unchanged) return "FAIL: ${r.name} already has a value and Overwrite is OFF"
            }
            // Overwrite OFF: keep an existing different value and carry on with the other subjects.
            if (prior && !overwrite && !strictNoOverwrite) {
                val same0 = if (v.equals("A", ignoreCase = true)) cur == "A" else cur == "P" && (r.marks?.t() ?: "") == v
                if (!same0) { same++; detail.append("${r.name}: $before (preserved; file $v); "); continue }
            }
            svc.note("${s.roll} $expName\n${r.name}: $v")
            if (v.equals("A", ignoreCase = true)) {
                if (cur == "A") {
                    same++
                    detail.append("${r.name}: A (same); ")
                } else {
                    if (!selectStatus(r, "A")) return "FAIL: ${r.name} could not select A"
                    changed++
                    if (prior) nUpd++ else nNew++
                    detail.append("${r.name}: $before->A; ")
                }
            } else {
                val num = v.toDoubleOrNull() ?: return "FAIL: ${r.name} invalid mark '$v'"
                if (r.total > 0 && num > r.total) return "FAIL: ${r.name} $v > ${r.total}"
                val already = (r.marks?.t() ?: "") == v && cur == "P"
                if (!already) {
                    if (cur != "P" && !selectStatus(r, "P")) return "FAIL: ${r.name} could not select P"
                    val r2 = readRows().getOrNull(i) ?: return "FAIL: Subject row $i disappeared"
                    val m = r2.marks ?: return "FAIL: ${r.name} marks field not found"
                    if (!setText(m, v)) return "FAIL: could not type marks for ${r.name}"
                    changed++
                    if (prior) nUpd++ else nNew++
                    detail.append("${r.name}: $before->$v; ")
                } else {
                    same++
                    detail.append("${r.name}: $v (same); ")
                }
            }
        }
        if (changed == 0 && same == 0) return "SKIP: no marks"
        if (changed == 0) return "SAME: already entered"
        if (dry) return "DRY: filled (blank subjects: $blanks)"

        val t0 = System.currentTimeMillis()
        stage("saving")
        val save = byId("monthly_save").firstOrNull() ?: return "FAIL: Save button not found"
        click(save)
        val errRe = Regex("select|valid|invalid|error|fail|required|must|cannot|can't|not allowed", RegexOption.IGNORE_CASE)
        val okRe = Regex("success|saved|updated", RegexOption.IGNORE_CASE)
        var confirmed = false
        val res = waitFor(25000) {
            val cb = byId("confirm_button").firstOrNull()
            if (cb != null && !confirmed) {
                val msg = byId("content_text").firstOrNull()?.t() ?: ""
                if (!msg.contains("close", ignoreCase = true)) {
                    Store.log(ctx, "  save dialog: $msg")
                    click(cb)
                    confirmed = true
                    Thread.sleep(600)
                }
            }
            val ta = svc.lastToastAt
            val tt = svc.lastToast
            if (ta >= t0 && tt.isNotEmpty()) {
                if (errRe.containsMatchIn(tt) && !okRe.containsMatchIn(tt)) "FAIL: Toast: $tt" else "OK: Toast: $tt"
            } else if (!onMonthly()) {
                "OK: page changed"
            } else null
        } ?: return "CHECK: outcome unknown after Save"
        return if (res.startsWith("OK") && blanks > 0) "$res (blank subjects: $blanks)" else res
    }

    // ---------- SBA (Result tab: 1st / 2nd / Final Term) ----------
    private fun onSba() = byId("rvResults").isNotEmpty()

    private class SbaRow(val name: String, val field: AccessibilityNodeInfo, val total: Int)

    /** The subject list sits inside an outer ScrollView: scroll the list first, then the page. */
    private fun scrollResults(forward: Boolean): Boolean {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        var n: AccessibilityNodeInfo? = byId("rvResults").firstOrNull()
        while (n != null) {
            val c = n.className?.toString().orEmpty()
            if ((c.endsWith("RecyclerView") || (c.endsWith("ScrollView") && !c.contains("Horizontal"))) &&
                n.performAction(action)) return true
            n = n.parent
        }
        return false
    }

    /** Scrolls the first scrollable container on the current screen. */
    private fun scrollPage(forward: Boolean): Boolean {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        svc.rootInActiveWindow?.let { queue.add(it) }
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (n.isScrollable && n.className?.toString()?.contains("Horizontal") != true && n.performAction(action)) return true
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return false
    }

    private fun scrollResultsToTop() {
        for (i in 0 until 30) {
            if (!scrollResults(false)) break
            Thread.sleep(300)
        }
    }

    private fun readSbaRows(etId: String, totId: String): List<SbaRow> {
        val root = roots().firstOrNull {
            it.findAccessibilityNodeInfosByViewId(vid("rvResults"))?.isNotEmpty() == true
        } ?: return emptyList()
        val nodes = ArrayList<AccessibilityNodeInfo>()
        dfs(root, nodes)
        val rows = ArrayList<SbaRow>()
        var name: String? = null
        var field: AccessibilityNodeInfo? = null
        for (n in nodes) {
            val id = n.viewIdResourceName
            if (id == vid("tvSubjectName")) {
                name = n.t(); field = null
            } else if (id == vid(etId)) {
                if (name != null && n.isVisibleToUser) field = n
            } else if (id == vid(totId)) {
                val f = field
                if (name != null && f != null) {
                    rows.add(SbaRow(name, f, n.t().filter { it.isDigit() }.toIntOrNull() ?: 0))
                }
            }
        }
        return rows
    }

    // First Term mode uses the imported SBA roster for Term 1 and a separate
    // reference for Term 2. Other modes retain the original single-term path.
    private var secondReference: Map<String, Student> = emptyMap()
    private var dualTerm = false
    private var term1Details = ""
    private var term2Details = ""

    private fun validMark(v: String, total: Int): Boolean {
        if (v.equals("A", true)) return true
        val n = v.toDoubleOrNull() ?: return false
        return n.isFinite() && n >= 0 && total > 0 && n <= total
    }

    private fun fillSbaDual(s: Student, expName: String, dry: Boolean): String {
        val ref = secondReference[s.formB] ?: return "SKIP: Second Term reference missing or duplicate"
        if (ref.roll != s.roll || !ref.nameSis.ifBlank { ref.nameForm }.equals(expName, true))
            return "SKIP: Second Term identity mismatch"
        val tab = byId("btn_result").firstOrNull() ?: return "FAIL: Result tab not found"
        if (!click(tab)) return "FAIL: Result tab not found"
        if (waitFor(slowScreenMs) { if (byId("etTermOneObtain").any { it.isVisibleToUser } &&
            byId("etTermTwoObtain").any { it.isVisibleToUser }) true else null } == null)
            return "FAIL: Both term fields not visible"
        scrollResultsToTop()
        val seen = linkedSetOf<String>()
        val missing1 = linkedSetOf<String>(); val missing2 = linkedSetOf<String>()
        val written1 = mutableListOf<String>(); val written2 = mutableListOf<String>()
        fun logTerms() { term1Details = written1.joinToString("; "); term2Details = written2.joinToString("; ") }
        var stall = 0
        try {
            for (page in 0 until 100) {
                if (stopFlag) return "STOP"
                val one = readSbaRows("etTermOneObtain", "tvTermOneTotal").filter { it.field.isVisibleToUser }
                val two = readSbaRows("etTermTwoObtain", "tvTermTwoTotal").filter { it.field.isVisibleToUser }
                if (one.isEmpty() || two.isEmpty()) return "FAIL: Subject rows unavailable"
                val before = seen.size
                for (a in one) {
                    val k = Subjects.canon(a.name)
                    if (!seen.add(k)) continue
                    val b = two.singleOrNull { Subjects.canon(it.name) == k }
                        ?: return "FAIL: Term Two row missing or ambiguous: ${a.name}"
                    val key1 = Subjects.find(a.name, s.marks.keys)
                    val key2 = Subjects.find(a.name, ref.marks.keys)
                    val v1 = key1?.let { s.marks[it] }.orEmpty().trim()
                    val v2 = key2?.let { ref.marks[it] }.orEmpty().trim()
                    val old1 = a.field.t(); val old2 = b.field.t()
                    if (v1.isNotEmpty() && !validMark(v1, a.total)) return "FAIL: invalid Term One ${a.name}"
                    // A valid existing SIS value is the secondary reference when CSV is blank.
                    val target2 = if (old2.isNotBlank() && !(overwrite && v2.isNotBlank())) old2 else v2
                    if (old1.isBlank() && v1.isBlank()) missing1.add(a.name)
                    if (!validMark(target2, b.total)) missing2.add(a.name)
                    if (v1.isNotBlank()) {
                        if (old1.isNotBlank() && !overwrite) written1.add("${a.name}=$old1 (preserved)")
                        else if (!old1.equals(v1, true)) {
                            if (!a.field.isEnabled || (!dry && !setText(a.field, v1))) return "FAIL: Term One ${a.name} input"
                            if (old1.isEmpty()) nNew++ else nUpd++
                            written1.add("${a.name}=$v1" + if (dry) " (planned)" else "")
                        } else written1.add("${a.name}=$old1 (same)")
                    } else written1.add("${a.name}=$old1 (untouched)")
                    if (target2.isBlank() || !validMark(target2, b.total)) written2.add("${a.name}=MISSING")
                    else if (old2.equals(target2, true)) written2.add("${a.name}=$old2 (existing)")
                    else {
                        if (!b.field.isEnabled || (!dry && !setText(b.field, target2))) return "FAIL: Term Two ${a.name} input"
                        if (old2.isEmpty()) nNew++ else nUpd++
                        written2.add("${a.name}=$target2" + if (dry) " (planned)" else "")
                    }
                    logTerms()
                }
                stall = if (seen.size == before) stall + 1 else 0
                if (stall >= 3 || !scrollResults(true)) break
                Thread.sleep(600)
                if (page == 99) return "FAIL: Subject scroll limit"
            }
            val required = s.marks.filterValues { it.isNotBlank() }.keys.map { Subjects.canon(it) }
            if (!seen.containsAll(required)) return "FAIL: Term One subject not found (needed: ${required.joinToString()}; seen: ${seen.joinToString()})"
            if (missing1.isNotEmpty() || missing2.isNotEmpty()) return "SKIP: " + (if (!dry && nNew + nUpd > 0) "ENTERED_NOT_SAVED; " else "") + listOfNotNull(
                missing1.takeIf { it.isNotEmpty() }?.let { "MISSING_TERM1_MARKS: ${it.joinToString()}" },
                missing2.takeIf { it.isNotEmpty() }?.let { "MISSING_TERM2_MARKS: ${it.joinToString()}" }).joinToString("; ")
            if (nNew == 0 && nUpd == 0) return "SAME: ALREADY_SAVED"
            if (dry) return "DRY: dual-term checked read-only; no fields changed or submitted"
            if (stopFlag) return "STOP"
            val sub = byId("btnSubmit").firstOrNull() ?: return "FAIL: Submit button not found"
            val t0 = System.currentTimeMillis()
            if (!click(sub)) return "FAIL: Submit click failed"
            var confirmed = false
            val res = waitFor(12000) {
                val cb = byId("confirm_button").firstOrNull()
                if (cb != null && !confirmed) {
                    val msg = byId("content_text").firstOrNull()?.t().orEmpty()
                    if ((msg.contains("submit", true) || msg.contains("save", true) || msg.contains("update", true)) &&
                        !Regex("not |invalid|error|fail|cannot|please", RegexOption.IGNORE_CASE).containsMatchIn(msg)) {
                        if (click(cb)) confirmed = true
                    }
                }
                val tt = svc.lastToast
                if (svc.lastToastAt >= t0 && tt.isNotBlank()) {
                    when {
                        Regex("invalid|error|fail|required|please|cannot", RegexOption.IGNORE_CASE).containsMatchIn(tt) -> "FAIL: Toast: $tt"
                        Regex("success|saved|updated|submitted", RegexOption.IGNORE_CASE).containsMatchIn(tt) -> "OK: SAVED_DUAL: $tt"
                        else -> null
                    }
                } else null
            } ?: "CHECK: outcome unknown after Submit"
            return res
        } finally { logTerms() }
    }

    /**
     * Enters ONE term only. The term column is chosen by id (etTermOneObtain / etTermTwoObtain / etTermThreeObtain),
     * so the other terms are never touched. Nothing is saved unless every subject passed its checks.
     */
    private fun fillSba(s: Student, expName: String, term: Int, dry: Boolean): String {
        val termName = when (term) { 1 -> "1st Term"; 2 -> "2nd Term"; else -> "Final Term" }
        svc.note("${s.roll} $expName\nSBA - $termName")
        stage("selecting_term")
        val rt = byId("btn_result").firstOrNull() ?: return "FAIL: Result tab not found"
        val etId = when (term) { 1 -> "etTermOneObtain"; 2 -> "etTermTwoObtain"; else -> "etTermThreeObtain" }
        val totId = when (term) { 1 -> "tvTermOneTotal"; 2 -> "tvTermTwoTotal"; else -> "tvTermThreeTotal" }

        // Do not treat the mere existence of rvResults as proof that Result is
        // selected: SIS can keep the fragment in the accessibility tree while
        // another profile tab is active. Tap the actual Result tab and verify
        // that the selected term's input fields are visible to the user.
        var resultOpened = false
        for (attempt in 1..3) {
            val freshTab = byId("btn_result").firstOrNull() ?: rt
            click(freshTab)
            val ready = waitFor(2500) {
                val fields = byId(etId)
                val totals = byId(totId)
                val visibleField = fields.any { it.isVisibleToUser }
                val visibleTotal = totals.any { it.isVisibleToUser }
                if (onSba() && visibleField && visibleTotal) true else null
            }
            if (ready == true) {
                resultOpened = true
                break
            }
            Thread.sleep(350)
        }
        if (!resultOpened) {
            Store.log(ctx, "  Result tab click/visibility verification failed for $termName")
            return "FAIL: Could not activate Result tab ($termName)"
        }
        Thread.sleep(500)

        stage("marks")
        scrollResultsToTop()
        val done = HashSet<String>()
        var changed = 0
        var same = 0
        var blanks = 0
        var scrolls = 0
        while (true) {
            if (stopFlag) return "STOP"
            val rows = readSbaRows(etId, totId)
            var progress = false
            for (rw in rows) {
                if (rw.name in done) continue
                done.add(rw.name)
                progress = true
                val key = Subjects.find(rw.name, s.marks.keys)
                if (key == null) {
                    Store.log(ctx, "  no CSV column for subject '${rw.name}'")
                    blanks++
                    continue
                }
                val cur = rw.field.t()
                if (cur.isNotEmpty()) anyPrior = true
                val v = (s.marks[key] ?: "").trim()
                if (v.isEmpty()) { blanks++; continue }
                val isA = v.equals("A", ignoreCase = true)
                if (!isA) {
                    val num = v.toDoubleOrNull() ?: return "FAIL: ${rw.name} invalid mark '$v'"
                    if (num < 0 || (rw.total > 0 && num > rw.total)) return "FAIL: ${rw.name} $v is outside 0-${rw.total}"
                }
                if (cur.equals(v, ignoreCase = true)) {
                    same++
                    detail.append("${rw.name}: $v (same); ")
                    continue
                }
                if (cur.isNotEmpty() && !overwrite) {
                    same++
                    detail.append("${rw.name}: $cur (preserved; CSV $v); ")
                    continue
                }
                if (!rw.field.isEnabled) return "FAIL: ${rw.name} - $termName is not open yet (field disabled)"
                svc.note("${s.roll} $expName\n${rw.name}: $v")
                if (!setText(rw.field, if (isA) "A" else v)) return "FAIL: could not type marks for ${rw.name}"
                changed++
                if (cur.isNotEmpty()) nUpd++ else nNew++
                detail.append("${rw.name}: ${if (cur.isEmpty()) "-" else cur}->$v; ")
            }
            if (!progress) break
            if (scrolls >= 8 || !scrollResults(true)) break
            scrolls++
            Thread.sleep(500)
        }
        if (changed == 0 && same == 0) return "SKIP: no marks"
        if (changed == 0) return "SAME: already entered"
        if (dry) {
            // Caller performs the guarded Back/discard navigation for every outcome,
            // including SAME and SKIP. This method never invokes Submit in Dry Run.
            return "DRY: $termName entered and validated locally (blank subjects: $blanks)"
        }

        stage("saving")
        val t0 = System.currentTimeMillis()
        val sub = byId("btnSubmit").firstOrNull() ?: return "FAIL: Submit button not found"
        click(sub)
        stage("verifying_save")
        val errRe = Regex("select|valid|invalid|error|fail|required|must|cannot|can't|not allowed", RegexOption.IGNORE_CASE)
        val okRe = Regex("success|saved|updated|submitted", RegexOption.IGNORE_CASE)
        var confirmed = false
        val res = waitFor(9000) {
            val cb = byId("confirm_button").firstOrNull()
            if (cb != null && !confirmed) {
                val msg = byId("content_text").firstOrNull()?.t() ?: ""
                if (!msg.contains("close", ignoreCase = true)) {
                    Store.log(ctx, "  submit dialog: $msg")
                    click(cb)
                    confirmed = true
                    Thread.sleep(600)
                }
            }
            val ta = svc.lastToastAt
            val tt = svc.lastToast
            if (ta >= t0 && tt.isNotEmpty()) {
                if (errRe.containsMatchIn(tt) && !okRe.containsMatchIn(tt)) "FAIL: Toast: $tt" else "OK: Toast: $tt"
            } else if (!onSba()) {
                "OK: page changed"
            } else null
        } ?: return "CHECK: outcome unknown after Submit"
        return if (res.startsWith("OK") && blanks > 0) "$res (blank subjects: $blanks)" else res
    }

    // ---------- run control ----------
    private fun kindOf(): String = when {
        nNew > 0 && nUpd > 0 -> "NEW+UPDATED"
        nNew > 0 -> "NEW"
        nUpd > 0 -> "UPDATED"
        else -> "SAME"
    }

    private fun finish(dry: Boolean) {
        val k = Report.counts(ctx)
        Store.log(ctx, "RUN FINISHED [${Store.scopeLabel()}]: existing ${k.pre}, new ${k.added}, updated ${k.updated}, fail ${k.failed}, pending ${k.pending}")
        var msg = if (stopFlag) "Stopped" else "Finished"
        if (!dry) {
            val ok = Exporter.saveText(ctx, Report.build(ctx), "sis_report_" + (if (Store.scope.isEmpty()) "monthly" else Store.scope) + "_" + Exporter.stamp() + ".csv")
            msg += if (ok) ". Report saved in Downloads/SISHelper" else ". Report could not be saved"
        }
        svc.note("$msg\nexisting ${k.pre} | new ${k.added} | updated ${k.updated} | fail ${k.failed}")
    }

    /** Why a stop was requested. The first reason wins. Cleared when a new run starts. */
    @Volatile var stopReason: String = ""

    /** Stop requested by a person on the tablet panel (default). */
    fun stop() { stop("user_stop") }

    fun stop(reason: String) {
        if (stopReason.isEmpty()) stopReason = reason
        stopFlag = true
    }

    /** Short, temporary glitches that usually succeed on a second try. */
    private fun isTransient(res: String): Boolean =
        res.startsWith("FAIL") && (res.contains("Search screen") || res.contains("Search button") ||
            res.contains("Form-B field") || res.contains("Update page did not open") ||
            res.contains("Monthly Test did not open") || res.contains("Monthly Test tab not") ||
            res.contains("Year/Month") || res.contains("Subject row") || res.contains("No subjects found") ||
            res.contains("Result tab did not open") || res.contains("Result tab not found"))

    /** Maps a raw result line (which may contain a student name or Form-B) to a safe, anonymous code. */
    private fun outcomeCode(res: String): String = when {
        res.contains("SAFETY STOP") -> "SAFETY_STOP"
        res.startsWith("OK") -> "OK"
        res.startsWith("SAME") -> "SAME"
        res.startsWith("DRY:") -> "DRY_OK"
        res.startsWith("SKIP") -> "SKIP_NO_MARKS"
        res.startsWith("CHECK") -> "OUTCOME_UNKNOWN"
        res.contains("Overwrite is OFF") || res.contains("Not overwritten") -> "OVERWRITE_BLOCKED"
        res.contains("Name mismatch") -> "NAME_MISMATCH"
        res.contains("Form-B mismatch") -> "FORMB_MISMATCH"
        res.contains("not found in search") -> "STUDENT_NOT_FOUND"
        res.contains("invalid mark") || res.contains("outside 0-") || res.contains(" > ") -> "INVALID_MARK"
        res.contains("not open yet") -> "TERM_NOT_OPEN"
        res.contains("Search") || res.contains("Form-B field") -> "SEARCH_FAILED"
        res.contains("Result tab") || res.contains("Monthly Test") || res.contains("Update page") ||
            res.contains("Year/Month") || res.contains("Subject row") || res.contains("No subjects") -> "SCREEN_NAVIGATION"
        res.contains("Toast") -> "SIS_REJECTED"
        else -> "FAILED_OTHER"
    }

    /** Local-only SBA first-term suggestions. Reads SIS; never edits or submits marks. */
    fun startSbaSuggestions(readOnlyMarks: Boolean = false): String? {
        if (running) return "Already running"
        Access.denyReason(ctx, false)?.let { return it }
        if (!Access.can(ctx, Access.P_SAVE_REPORT)) return "Report export is not allowed"
        val students = Store.load(ctx, "sba1")
        if (students.isEmpty()) return "Import the SBA student CSV first"
        fun middle(section: String): Boolean = Regex("^(?:class\\s*)?([678])(?:\\s*[-/ ]\\s*[A-Za-z]+)?$", RegexOption.IGNORE_CASE).matches(section.trim())
        if (students.any { !middle(it.section) }) return "SBA CSV must contain only Class 6, 7 or 8 sections"
        // Skip missing/invalid IDs and ALL occurrences of duplicate IDs. Never guess identity.
        val idCounts = students.filter { it.formB.matches(Regex("[0-9]{13}")) }
            .groupingBy { it.formB }.eachCount()
        fun skipReason(s: Student): String? = when {
            s.formB.isBlank() -> "SKIPPED - missing B-Form"
            !s.formB.matches(Regex("[0-9]{13}")) -> "SKIPPED - invalid B-Form"
            (idCounts[s.formB] ?: 0) > 1 -> "SKIPPED - duplicate B-Form"
            else -> null
        }
        stopFlag = false; stopReason = ""; pauseRequested = false; paused = false; running = true
        val now = System.currentTimeMillis()
        live = LiveState(true, if (readOnlyMarks) "SBA 1st Term saved marks (read only)" else "SBA 1st Term suggestions (read only)", students.size, 0, 0, 0, 0, 0, 0, "", "", "starting", false, now, now, false, "running")
        val thread = Thread {
            val rows = mutableListOf<List<String>>(listOf("Class / Section", "Roll", "Student", "Subject", "Existing marks", "Maximum", "Suggested marks", "Status"))
            var done = 0; var ok = 0; var failed = 0; var skipped = 0
            var completion = "failed"
            try {
                val err = openSisToSearch(readOnly = true)
                if (err != null || !onSearch()) error(err ?: "Search unavailable")
                for ((i, s) in students.withIndex()) {
                    if (stopFlag) break
                    Access.denyReason(ctx, false)?.let { stop(it) }
                    if (svc.isScreenLockedOrOff()) stop("screen_locked")
                    while (pauseRequested && !stopFlag) { paused = true; live = live?.copy(paused = true); Thread.sleep(200) }
                    paused = false
                    if (stopFlag) break
                    val name = s.nameSis.ifBlank { s.nameForm }
                    val reason = skipReason(s)
                    if (reason != null) {
                        rows.add(listOf(s.section, s.roll, name, "", "", "", "", reason))
                        skipped++; done++
                        svc.note("SBA $reason: ${s.section} / ${s.roll} / $name")
                        live = live?.copy(row=i+1, name=name, roll=s.roll, stage="skipped", processed=done, ok=ok, failed=failed, skipped=skipped, updatedAt=System.currentTimeMillis())
                        continue
                    }
                    live = live?.copy(row=i+1, name=name, roll=s.roll, stage="searching", paused=false, updatedAt=System.currentTimeMillis())
                    svc.note("SBA suggestions ${i+1}/${students.size}: $name")
                    var success = false
                    try {
                        check(ensureSearch(readOnly = true)) { "Search unavailable" }
                        val field = byId("et_form_b").firstOrNull() ?: error("Search field missing")
                        check(setText(field, s.formB)) { "Search input failed" }
                        val button = byId("btn_search").firstOrNull() ?: error("Search button missing")
                        check(click(button)) { "Search failed" }
                        val row = waitFor(slowScreenMs) { findRow(name, s.section, s.formB) } ?: error("Student not found")
                        check(click(row)) { "Profile open failed" }
                        check(waitFor(slowScreenMs) { if (byId("btn_result").isNotEmpty() && !onSearch()) true else null } == true) { "Profile unavailable" }
                        val shownB = byId("et_form_b").firstOrNull()?.t().orEmpty().filter { it.isDigit() }
                        val shownName = byId("et_student_name").firstOrNull()?.t().orEmpty()
                        check(shownB == s.formB && shownName.isNotBlank() && sim(shownName, name) >= 0.8) { "Profile identity mismatch" }
                        val tab = byId("btn_result").firstOrNull() ?: error("Result tab missing")
                        check(click(tab)) { "Result tab unavailable" }
                        check(waitFor(slowScreenMs) { if (byId("etTermOneObtain").any { it.isVisibleToUser } && byId("tvTermOneTotal").any { it.isVisibleToUser }) true else null } == true) { "First term unavailable" }
                        live = live?.copy(stage="reading_subjects", updatedAt=System.currentTimeMillis())
                        val values = linkedMapOf<String, Pair<String, Int>>()
                        var complete = false
                        // Start at the top so that the average does not omit earlier subjects.
                        val rv = byId("rvResults").firstOrNull() ?: error("Result list missing")
                        var top = false
                        for (p in 0 until 100) {
                            if (stopFlag) break
                            if (!rv.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) { top = true; break }
                            Thread.sleep(350)
                        }
                        check(top) { "Could not confirm top of subject list" }
                        for (p in 0 until 100) {
                            if (stopFlag) break
                            val visible = readSbaRows("etTermOneObtain", "tvTermOneTotal").filter { it.field.isVisibleToUser }
                            check(visible.isNotEmpty()) { "No subject rows" }
                            for (r in visible) {
                                check(r.name.isNotBlank() && r.total > 0) { "Unknown subject or maximum" }
                                val v = Pair(r.field.t(), r.total)
                                check(!values.containsKey(r.name) || values[r.name] == v) { "Ambiguous subject rows" }
                                values[r.name] = v
                            }
                            val scroll = byId("rvResults").firstOrNull() ?: error("Result list lost")
                            if (!scroll.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) { complete = true; break }
                            Thread.sleep(450)
                        }
                        check(complete && !stopFlag) { "Incomplete subject list" }
                        val numeric = values.values.mapNotNull { (v, max) ->
                            val n = v.toDoubleOrNull()
                            if (n != null && n >= 0 && n <= max) Pair(n, max) else null
                        }
                        // Absent or invalid values make the average ambiguous: do not suggest marks.
                        val invalid = values.values.any { (v, max) -> v.isNotBlank() && (v.toDoubleOrNull()?.let { it >= 0 && it <= max } != true) }
                        val maxSum = numeric.sumOf { it.second.toDouble() }
                        val ratio = if (maxSum > 0 && !invalid) numeric.sumOf { it.first } / maxSum else null
                        for ((subject, v) in values) {
                            val (existing, max) = v
                            val suggested = if (!readOnlyMarks && existing.isBlank() && ratio != null) (ratio * max).roundToInt().coerceIn(0, max).toString() else ""
                            val status = when { existing.isNotBlank() -> "EXISTING - unchanged"; readOnlyMarks -> "BLANK"; ratio == null -> "REVIEW - no valid average"; else -> "SUGGESTION ONLY" }
                            rows.add(listOf(s.section, s.roll, name, subject, existing, max.toString(), suggested, status))
                        }
                        success = true
                    } catch (e: Exception) {
                        rows.add(listOf(s.section, s.roll, name, "", "", "", "", "READ ERROR: ${e.message}"))
                    }
                    if (!onSearch() && !closeDryRunAndReturnToSearch()) { stop("unsafe_navigation"); break }
                    done++; if (success) ok++ else failed++
                    live = live?.copy(processed=done, ok=ok, failed=failed, skipped=skipped, updatedAt=System.currentTimeMillis())
                }
                completion = if (stopFlag) "stopped" else "completed"
            } catch (e: Exception) { svc.note("SBA suggestions: ${e.message}") }
            finally {
                try {
                    val summary = listOf(listOf("Metric", "Value"), listOf("Scope", "SBA First Term / Classes 6-8"), listOf("Mode", if (readOnlyMarks) "READ ONLY - saved marks and blanks" else "READ ONLY - suggestions, not actual marks"), listOf("Status", completion), listOf("Total students", students.size.toString()), listOf("Processed", done.toString()), listOf("Read successfully", ok.toString()), listOf("Skipped invalid/missing/duplicate B-Form", skipped.toString()), listOf("Errors", failed.toString()))
                    val saved = SbaSuggestions.export(ctx, rows, summary, readOnlyMarks)
                    svc.note("SBA suggestions $completion: $done/${students.size}. " + if (saved) "Excel saved in Downloads/SISHelper" else "Excel export failed")
                } catch (_: Exception) { svc.note("SBA suggestions: Excel export failed") }
                running = false; paused = false; pauseRequested = false
                live = live?.copy(finished=true, paused=false, status=completion, stage="", updatedAt=System.currentTimeMillis())
            }
        }
        thread.isDaemon = true; thread.start(); return null
    }

    /** Separate read-only workflow. No call to process(), fillMonthly(), or fillSba(). */
    fun startVerification(limit: Int = 0): String? {
        if (running) return "Already running"
        Access.denyReason(ctx, false)?.let { return it }
        if (!Access.can(ctx, Access.P_SAVE_REPORT)) return "Report export is not allowed"
        val master = Verification.master(ctx)
        val keys = (0 until master.length()).map { Verification.key(master.getJSONObject(it).optString("b")) }
        if (keys.any { it.length != 13 } || keys.distinct().size != keys.size) return "Invalid or duplicate B-Form in master"
        stopFlag = false; stopReason = ""; pauseRequested = false; paused = false; running = true
        val started = System.currentTimeMillis()
        val end = if (limit > 0) minOf(limit, master.length()) else master.length()
        live = LiveState(true, "Monthly verification", end, 0, 0, 0, 0, 0, 0, "", "", "starting", false, started, started, false, "running")
        val thread = Thread {
            var completion = "stopped"
            try {
                live = live?.copy(stage="opening_sis", updatedAt=System.currentTimeMillis())
                val navError = openSisToSearch(readOnly = true)
                if (navError != null || stopFlag || !onSearch()) {
                    completion = "failed"
                    svc.note("Verification navigation: ${navError ?: "Search unavailable or stopped"}")
                    return@Thread
                }
                val done = verifyQueue(end, listOf("VERIFIED", "PARTIAL DATA", "NO RESULT FOUND"),
                    info = { i -> master.getJSONObject(i).let { it.optString("name") to it.optString("enrollment") } },
                    saved = { i -> Verification.records(ctx).optJSONObject(Verification.key(master.getJSONObject(i).getString("b"))) },
                    verify = { i -> verifyStudent(master.getJSONObject(i)) },
                    save = { i, r -> Verification.save(ctx, Verification.key(master.getJSONObject(i).getString("b")), r) })
                completion = if (!stopFlag && done == end) "completed" else "stopped"
                if (!Access.can(ctx, Access.P_SAVE_REPORT) || !Verification.export(ctx, completion)) svc.note("Verification saved; Excel export unavailable")
                else svc.note("Verification $completion; Excel saved in Downloads/SISHelper")
            } catch (e: Exception) { completion = "failed"; svc.note("Verification failed: ${e.javaClass.simpleName}") }
            finally { running = false; paused = false; pauseRequested = false; live = live?.copy(finished=true, paused=false, status=completion, stage="", updatedAt=System.currentTimeMillis()) }
        }
        thread.isDaemon = true; thread.start(); return null
    }

    private fun verifyStudent(s: org.json.JSONObject): org.json.JSONObject {
        val r = org.json.JSONObject().put("found",false).put("opened",false).put("read",false)
        fun fail(status: String, detail: String): org.json.JSONObject = r.put("status",status).put("error",detail)
        val b = Verification.key(s.getString("b"))
        // Only navigate known screens. Do not use generic dialog dismissal or entry workflow.
        if (!onSearch()) {
            val err = openSisToSearch(readOnly = true); if (err != null || !onSearch()) return fail("READ ERROR", err ?: "Search unavailable")
        }
        val form = s.optString("form", b)
        val byForm = form.length == 13
        clearIfFilled(if (byForm) "et_enrollment_no" else "et_form_b")
        val field = byId(if (byForm) "et_form_b" else "et_enrollment_no").firstOrNull() ?: return fail("READ ERROR", "Search field missing")
        if (!setText(field, if (byForm) form else s.optString("enrollment"))) return fail("READ ERROR", "Search input failed")
        val search = byId("btn_search").firstOrNull() ?: return fail("READ ERROR", "Search button missing")
        if (!click(search)) return fail("READ ERROR", "Search failed")
        // Search results may omit B-Form or format it with other text. Use the
        // existing SIS row locator only to OPEN a candidate; never read marks
        // until the profile's exact B-Form and name have been verified below.
        fun candidate(): AccessibilityNodeInfo? {
            val rv = byId("rv_students").firstOrNull() ?: return null
            for (i in 0 until rv.childCount) {
                val row = rv.getChild(i) ?: continue
                val texts = ArrayList<String>(); collectNodeTexts(row, texts)
                if (texts.any { Verification.key(it) == b && it.any { ch -> ch.isDigit() } }) return row
            }
            return findRow(s.optString("name"), s.optString("section"), form)
                ?: if (rv.childCount == 1) rv.getChild(0) else null
        }
        val row = waitFor(slowScreenMs) { candidate() }
            ?: return fail("STUDENT NOT FOUND", "No matching search result row; profile not opened")
        live = live?.copy(stage="opening_student_profile")
        if (!click(row)) return fail("READ ERROR", "Search result row did not accept click")
        val profile = waitFor(slowScreenMs) { if (onUpdate() && !onSearch()) true else null }
        if (profile == null) return fail("READ ERROR", "Student profile did not open after row click; inspect SIS screen")
        val shownB = Verification.key(byId("et_form_b").firstOrNull()?.t().orEmpty())
        val name = byId("et_student_name").firstOrNull()?.t().orEmpty()
        val wanted = s.optString("name")
        if ((byForm && shownB != form) || name.isBlank() || (wanted.isNotBlank() && sim(name, wanted) < 0.8)) {
            closeVerification(); return fail("PROFILE MISMATCH", "Profile B-Form or name could not be verified")
        }
        r.put("found",true).put("name", name)
            .put("father", fatherName())
            .put("class", byId("et_class").firstOrNull()?.t().orEmpty())
        live = live?.copy(stage="opening_monthly_test")
        val tab = byId("btn_monthly_test").firstOrNull()
        if (tab == null || !click(tab) || waitFor(slowScreenMs) { if(onMonthly()) true else null } == null) {
            closeVerification(); return fail("MONTHLY TEST NOT AVAILABLE", "Monthly Test screen unavailable")
        }
        r.put("opened",true)
        // Changing the Year/Month dropdowns only changes what is shown; nothing is saved here.
        if (selectPeriod() != null) { closeVerification(); return fail("READ ERROR", "Month/year not confirmed") }
        live = live?.copy(stage="reading_subjects")
        val ready = waitFor(slowScreenMs) { if (byId("monthly_subject_name").isNotEmpty()) true else { if (clearNetworkError()) Thread.sleep(2000); null } }
        if (ready == null) { closeVerification(); return fail("NO RESULT FOUND", "No subject rows exposed") }
        val subjects = org.json.JSONArray()
        val seen = linkedMapOf<String, Pair<String,String>>()
        val labelsForVerification = linkedMapOf<String,String>()
        var partial = false
        // Collect only the row-local name/marks/total IDs, without interacting with fields.
        // If a scrollable list is present, traverse it; stop on no progress or a safety bound.
        for (page in 0 until 100) {
            if (stopFlag) break
            val names = byId("monthly_subject_name").filter { it.isVisibleToUser }
            if (names.isEmpty()) { partial = true; break }
            for (n in names) {
                val label = n.t(); if (label.isBlank()) { partial = true; continue }
                var parent: AccessibilityNodeInfo? = n.parent
                var mark: AccessibilityNodeInfo? = null; var total: AccessibilityNodeInfo? = null
                for (depth in 0 until 5) {
                    val p = parent ?: break
                    val ns = ArrayList<AccessibilityNodeInfo>(); dfs(p,ns)
                    if (ns.count { it.viewIdResourceName == vid("monthly_subject_name") } != 1) break
                    mark = ns.firstOrNull { it.viewIdResourceName == vid("monthly_subject_marks") }
                    total = ns.firstOrNull { it.viewIdResourceName == vid("monthly_subject_total") }
                    if (mark != null && total != null) break
                    parent = p.parent
                }
                val k = Verification.subjectKey(label)
                labelsForVerification.putIfAbsent(k, label)
                val value = Pair(mark?.t().orEmpty(), total?.t().orEmpty())
                if (mark == null || total == null) partial = true
                if (seen.containsKey(k) && seen[k] != value) partial = true
                seen[k] = value
                if (value.first.isBlank() || value.second.isBlank()) partial = true
            }
            val scroll = names.firstOrNull()?.let { n ->
                var p: AccessibilityNodeInfo? = n
                while (p != null && !p.isScrollable) p = p.parent
                p
            } ?: break
            val before = names.map { it.t() }.joinToString("|")
            if (!scroll.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) break
            val changed = waitFor(2500) {
                val now = byId("monthly_subject_name").filter { it.isVisibleToUser }.joinToString("|") { it.t() }
                if (now.isNotBlank() && now != before) true else null
            }
            if (changed == null) { partial = true; break }
            if (page == 99) partial = true
        }
        for ((k,v) in seen) {
            // Recover exact display label from collected rows (first spelling is retained below).
            subjects.put(org.json.JSONObject().put("name", labelsForVerification[k] ?: k).put("obtained",v.first).put("total",v.second))
        }
        r.put("subjects",subjects).put("read",seen.isNotEmpty())
        val safe = closeVerification()
        if (!safe) return fail("READ ERROR", "Could not safely return to search")
        return when { seen.isEmpty() -> fail("NO RESULT FOUND", "No readable subjects"); partial -> fail("PARTIAL DATA", "Missing or ambiguous subject data"); else -> r.put("status","VERIFIED").put("error","") }
    }

    fun startSbaVerification(limit: Int): String? {
        if (running) return "Already running"
        Access.denyReason(ctx, false)?.let { return it }
        if (!Access.can(ctx, Access.P_SAVE_REPORT)) return "Report export is not allowed"
        val list = SbaVerification.students(ctx)
        if (list.isEmpty()) return "Import SBA 1st and 2nd Term files first"
        stopFlag = false; stopReason = ""; pauseRequested = false; paused = false; running = true
        val end = if (limit > 0) minOf(limit, list.size) else list.size
        val started = System.currentTimeMillis()
        live = LiveState(true, "SBA verification", end, 0, 0, 0, 0, 0, 0, "", "", "starting", false, started, started, false, "running")
        Thread {
            var completion = "stopped"
            try {
                val navError = openSisToSearch(readOnly = true)
                if (navError != null || !onSearch()) { completion = "failed"; svc.note("SBA verification: ${navError ?: "Search unavailable"}"); return@Thread }
                val done = verifyQueue(end, listOf("READ"),
                    info = { i -> list[i].nameSis to list[i].roll },
                    saved = { i -> SbaVerification.get(ctx, list[i]) },
                    verify = { i -> verifySba(list[i]) },
                    save = { i, r -> SbaVerification.save(ctx, list[i], r) })
                completion = if (!stopFlag && done == end) "completed" else "stopped"
                svc.note(if (SbaVerification.export(ctx)) "SBA verification $completion; Excel saved in Downloads/SISHelper" else "Excel export failed")
            } catch (e: Exception) { completion = "failed"; svc.note("SBA verification failed: ${e.javaClass.simpleName}") }
            finally { running = false; paused = false; pauseRequested = false; live = live?.copy(finished = true, status = completion) }
        }.apply { isDaemon = true }.start()
        return null
    }

    /** Opens one student and reads both terms. Never types in a marks field and never submits. */
    private fun verifySba(s: Student): org.json.JSONObject {
        fun fail(status: String, detail: String) = org.json.JSONObject().put("status", status).put("error", detail)
        if (!onSearch()) openSisToSearch(readOnly = true)
        if (!onSearch()) return fail("READ ERROR", "Search unavailable")
        val byFormB = s.formB.length == 13
        val field = byId(if (byFormB) "et_form_b" else "et_enrollment_no").firstOrNull()
        if (field == null) return fail("SEARCH FIELD MISSING", if (byFormB) "B-Form field not found" else "No B-Form, and no enrollment search field found")
        clearIfFilled(if (byFormB) "et_enrollment_no" else "et_form_b")
        if (!setText(field, if (byFormB) s.formB else s.roll)) return fail("READ ERROR", "Search input failed")
        val search = byId("btn_search").firstOrNull() ?: return fail("READ ERROR", "Search button missing")
        click(search)
        val row = waitFor(slowScreenMs) { findRow(s.nameSis.ifBlank { s.nameForm }, s.section, s.formB)
                ?: byId("rv_students").firstOrNull()?.let { if (it.childCount == 1) it.getChild(0) else null } }
            ?: return fail("STUDENT NOT FOUND", "No matching search result")
        click(row)
        waitFor(slowScreenMs) { if (byId("btn_result").isNotEmpty()) true else null }
            ?: return fail("READ ERROR", "Profile/Result button did not open")
        Thread.sleep(600)
        val name = byId("et_student_name").firstOrNull()?.t().orEmpty()
        val shownB = byId("et_form_b").firstOrNull()?.t().orEmpty().filter { it.isDigit() }
        val wanted = s.nameSis.ifBlank { s.nameForm }
        if (name.isBlank() || (wanted.isNotBlank() && sim(name, wanted) < 0.8) || (byFormB && shownB != s.formB))
            return fail("PROFILE MISMATCH", "Name or B-Form does not match")
        val father = fatherName()
        val className = byId("et_class").firstOrNull()?.t().orEmpty()
        val tab = byId("btn_result").firstOrNull() ?: return fail("READ ERROR", "Result tab not found")
        click(tab)
        waitFor(slowScreenMs) { if (byId("etTermOneObtain").any { it.isVisibleToUser }) true else null }
            ?: return fail("READ ERROR", "Result fields not visible")
        scrollResultsToTop()
        val one = org.json.JSONObject(); val two = org.json.JSONObject()
        var stall = 0
        for (page in 0 until 60) {
            val before = one.length() + two.length()
            for (a in readSbaRows("etTermOneObtain", "tvTermOneTotal")) one.put(a.name, "${a.field.t().trim()}|${a.total}")
            for (b in readSbaRows("etTermTwoObtain", "tvTermTwoTotal")) two.put(b.name, "${b.field.t().trim()}|${b.total}")
            stall = if (one.length() + two.length() == before) stall + 1 else 0
            if (stall >= 3 || stopFlag || !scrollResults(true)) break
            Thread.sleep(600)
        }
        if (one.length() + two.length() == 0 || (one.length() > 0 && two.length() > 0 && one.length() != two.length())) return fail("READ ERROR", "Subject list was not fully read")
        return org.json.JSONObject().put("status", "READ").put("1st", one).put("2nd", two)
            .put("name", name).put("father", father).put("class", className)
    }

    private fun clearIfFilled(id: String) {
        byId(id).firstOrNull()?.let { if (!it.isShowingHintText && !it.text.isNullOrBlank()) setText(it, "") }
    }

    /** The profile may use a different id from the search screen, so accept any father-name field. */
    private fun fatherName(): String = all().firstOrNull {
        val id = it.viewIdResourceName.orEmpty().lowercase()
        id.contains("father") && !id.contains("cnic") && !it.isShowingHintText && !it.text.isNullOrBlank() &&
            !it.text.toString().trim().startsWith("Father", true)
    }?.text?.toString()?.trim().orEmpty()

    /** Presses OK on "Unable to connect" and Retry on a Monthly Test load error. */
    private fun clearNetworkError(): Boolean {
        val retry = byId("monthly_retry").firstOrNull { it.isVisibleToUser }
        if (retry != null) return click(retry)
        val message = byId("content_text").firstOrNull()?.t().orEmpty()
        if (!message.contains("connect", true)) return false
        return byId("confirm_button").firstOrNull()?.let { click(it) } == true
    }

    /**
     * Resumes where the last run stopped: new students first, then the failed ones once more.
     * Records are only forgotten by "Clear verification progress". Returns the number processed.
     */
    private fun verifyQueue(
        end: Int, good: List<String>, info: (Int) -> Pair<String, String>,
        saved: (Int) -> org.json.JSONObject?, verify: (Int) -> org.json.JSONObject,
        save: (Int, org.json.JSONObject) -> Unit
    ): Int {
        val old = (0 until end).associateWith { saved(it)?.optString("status") }
        val okSet = old.filterValues { it != null && it in good }.keys.toMutableSet()
        val badSet = old.filterValues { it != null && it !in good }.keys.toMutableSet()
        val fresh = old.filterValues { it == null }.keys.toList()
        val queue = fresh + badSet.toList()
        val failedFresh = mutableListOf<Int>()
        var streak = 0
        fun publish() {
            live = live?.copy(processed = okSet.size + badSet.size, ok = okSet.size, failed = badSet.size,
                updatedAt = System.currentTimeMillis())
        }
        fun one(i: Int): Boolean {
            val (name, roll) = info(i)
            live = live?.copy(row = i + 1, name = name, roll = roll, stage = "verifying")
            svc.note("Verification ${i + 1}/$end: $name")
            var result = org.json.JSONObject()
            for (attempt in 1..3) {
                result = try { verify(i) } catch (e: Exception) {
                    org.json.JSONObject().put("status", "READ ERROR").put("error", e.javaClass.simpleName)
                }
                val status = result.optString("status")
                if (stopFlag || status in good) break
                val network = clearNetworkError()
                if (!network && status != "READ ERROR") break
                Thread.sleep(3000)
                backToSearch()
            }
            if (stopFlag) return false
            save(i, result)
            if (result.optString("status") in good) { okSet.add(i); badSet.remove(i); streak = 0 }
            else { badSet.add(i); okSet.remove(i); streak++ }
            publish()
            clearNetworkError()
            if (!backToSearch() && (openSisToSearch(readOnly = true) != null || !onSearch())) {
                stop("unsafe_navigation"); return false
            }
            if (streak >= 8) { svc.note("8 failures in a row: check the internet, then resume"); stop("repeated_failures"); return false }
            return true
        }
        fun ready(): Boolean {
            Access.denyReason(ctx, false)?.let { stop(it) }
            if (svc.isScreenLockedOrOff()) stop("screen_locked")
            while (pauseRequested && !stopFlag) { paused = true; live = live?.copy(paused = true); Thread.sleep(200) }
            paused = false
            return !stopFlag
        }
        publish()
        for (i in queue) {
            if (!ready() || !one(i)) break
            if (i in fresh && i in badSet) failedFresh.add(i)
        }
        // Students that failed for the first time in this run get one more try at the end.
        streak = 0
        for (i in failedFresh) if (!ready() || !one(i)) break
        return okSet.size + badSet.size
    }

    /**
     * Leaves a profile or result screen without saving. The SBA result screen is not one that
     * closeVerification recognises, so it uses the same Back-only exit as a Dry Run.
     */
    private fun backToSearch(): Boolean =
        onSearch() || closeVerification() || closeDryRunAndReturnToSearch()

    private fun closeVerification(): Boolean {
        repeat(4) {
            if (onSearch()) return true
            val dialog = byId("confirm_button").firstOrNull()
            if (dialog != null) {
                val msg = byId("content_text").firstOrNull()?.t().orEmpty()
                if (!msg.contains("without updating", true) && !msg.contains("without saving", true) && !msg.contains("discard", true)) return false
                if (!click(dialog)) return false
            } else {
                if (!onMonthly() && !onUpdate()) return false
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            }
            Thread.sleep(700)
        }
        return onSearch()
    }

    /**
     * Local (floating panel) entry point; behaviour is unchanged.
     * Returns null when the run started, otherwise the reason it did not start.
     */
    fun start(dry: Boolean, limit: Int, onlyFailed: Boolean, tab: Int, term: Int, overwriteOn: Boolean): String? =
        begin(dry, limit, onlyFailed, tab, term, overwriteOn, null, false)

    /**
     * Remote entry point. Progress is reported to [listener]. With Overwrite OFF the Monthly Test
     * tab also refuses to change an existing value. Returns null on success, else the reason.
     */
    fun startRemote(
        dry: Boolean, limit: Int, onlyFailed: Boolean, tab: Int, term: Int, overwriteOn: Boolean, listener: RunListener
    ): String? = begin(dry, limit, onlyFailed, tab, term, overwriteOn, listener, !overwriteOn)

    private fun begin(
        dry: Boolean, limit: Int, onlyFailed: Boolean, tab: Int, term: Int, overwriteOn: Boolean,
        listener: RunListener?, strict: Boolean
    ): String? {
        if (running) { svc.note("Already running"); return "Already running" }
        if (tab != 1 && tab != 2) return "Invalid tab"
        // Authorization is checked here as well as in the UI: no route can start a job without it.
        val deny = Access.denyReason(ctx, listener != null)
        if (deny != null) { svc.note(deny); return deny }
        if (tab == 2 && term !in 1..3) { svc.note("Select a term first"); return "Select a term first" }
        curTab = tab
        curTerm = term
        overwrite = overwriteOn
        strictNoOverwrite = strict
        listenerRef = listener
        pauseRequested = false
        paused = false
        curRow = 0
        Store.scope = if (tab == 2) "sba$term" else ""
        val label = Store.scopeLabel()
        dualTerm = tab == 2 && term == 1
        secondReference = if (dualTerm) Store.secondTerm(ctx) else emptyMap()
        if (dualTerm && secondReference.isEmpty()) return "Import the separate SBA Second Term CSV first"
        val everyone = Store.load(ctx)
        if (dualTerm && everyone.filter { it.formB.matches(Regex("[0-9]{13}")) }.groupBy { it.formB }.any { it.value.size > 1 })
            return "Duplicate Form-B in First Term roster; resolve duplicates before running"
        val list = if (onlyFailed) everyone.filter { (Store.status(ctx, it.formB) ?: "").startsWith("FAIL") } else everyone
        if (list.isEmpty()) {
            val why = if (onlyFailed) "No failed students" else "No students: import the CSV first"
            svc.note(why)
            return why
        }
        stopFlag = false
        stopReason = ""
        running = true
        // Full-class Dry Run intentionally ignores the live-run limit.
        val plannedTotal = if (!dry && limit > 0) minOf(limit, list.size) else list.size
        val t = Thread {
            var failStreak = 0
            var successCount = 0
            var failedCount = 0
            var skippedCount = 0
            var completedCount = 0
            val studentLines = StringBuilder()
            val dualRows = mutableListOf<List<String>>()
            fun dualRow(s: Student, status: String, result: String) {
                if (dualTerm) dualRows.add(listOf(s.roll, s.nameSis.ifBlank { s.nameForm }, s.section, s.formB, status, result, term1Details, term2Details))
            }
            val total = list.size

            // anonymised counters for the remote dashboard
            var okN = 0
            var sameN = 0
            var failN = 0
            var skipN = 0
            var processedN = 0
            val reasons = LinkedHashMap<String, Int>()
            val failedRows = ArrayList<Int>()
            var abort: String? = null
            var abortKind: String? = null
            fun tally(index: Int, code: String) {
                processedN++
                if (code == "SAME") sameN++
                when {
                    code == "OK" || code == "SAME" || code == "DRY_OK" -> okN++
                    code.startsWith("SKIP") -> skipN++
                    else -> {
                        failN++
                        reasons[code] = (reasons[code] ?: 0) + 1
                        if (failedRows.size < 200) failedRows.add(index + 1)
                    }
                }
                live = live?.copy(processed = processedN, ok = okN, same = sameN, failed = failN, skipped = skipN,
                    updatedAt = System.currentTimeMillis())
                try { listener?.onStudent(index + 1, plannedTotal, processedN, okN, failN, skipN, code) } catch (_: Exception) { }
            }

            val startedMs = System.currentTimeMillis()
            live = LiveState(dry, label, plannedTotal, 0, 0, 0, 0, 0, 0, "", "", "starting", false, startedMs, startedMs, false, "running")
            try { listener?.onStarted(plannedTotal) } catch (_: Exception) { }
            try {
                // Open SIS > Students > Search Students automatically (no-op when already there).
                svc.note("Opening SIS: Students > Search Students")
                if (svc.isScreenLockedOrOff()) stop("screen_locked")
                val navErr = if (stopFlag) null else openSisToSearch()
                if (navErr != null && !stopFlag) {
                    abort = navErr
                    abortKind = "navigation"
                    Store.log(ctx, "NAVIGATION FAILED: $navErr")
                }
                for ((index, s) in list.take(if (abort == null) list.size else 0).withIndex()) {
                    if (!stopFlag && svc.isScreenLockedOrOff()) stop("screen_locked")
                    if (!stopFlag) Access.stopReasonIfBlocked(ctx)?.let { stop(it) }
                    if (stopFlag) break
                    if (!dry && limit > 0 && completedCount >= limit) break
                    if (pauseRequested) {
                        // Paused between students: nothing is half-done. On resume the SIS screen is
                        // re-verified (the person may have used the tablet meanwhile) before continuing.
                        paused = true
                        live = live?.copy(paused = true, updatedAt = System.currentTimeMillis())
                        stage("paused")
                        svc.note("Paused. Waiting for Resume")
                        try { listener?.onPaused() } catch (_: Exception) { }
                        while (pauseRequested && !stopFlag) {
                            Access.stopReasonIfBlocked(ctx)?.let { stop(it) }
                            Thread.sleep(300)
                        }
                        paused = false
                        live = live?.copy(paused = false, updatedAt = System.currentTimeMillis())
                        if (stopFlag) break
                        stage("resuming")
                        try { listener?.onResumed() } catch (_: Exception) { }
                        val resumeErr = openSisToSearch()
                        if (resumeErr != null && !stopFlag) {
                            abort = resumeErr
                            abortKind = "navigation"
                            Store.log(ctx, "RESUME NAVIGATION FAILED: $resumeErr")
                            break
                        }
                        if (stopFlag) break
                    }
                    val studentName = s.nameSis.ifBlank { s.nameForm }
                    curRow = index + 1
                    live = live?.copy(row = index + 1, name = studentName, roll = s.roll, updatedAt = System.currentTimeMillis())
                    stage("starting")
                    svc.note("Student ${index + 1} of $total\n${s.roll} $studentName\n${if (dry) "DRY RUN" else "Processing"}")
                    term1Details = ""; term2Details = ""
                    if (!s.formB.matches(Regex("[0-9]{13}")) || (!dualTerm && s.marks.values.all { it.isBlank() }) || (dualTerm && s.section.isBlank())) {
                        skippedCount++
                        val why = if (!s.formB.matches(Regex("[0-9]{13}"))) "SKIP: Form-B missing or invalid" else if (dualTerm && s.section.isBlank()) "SKIP: Student not found in search (missing section)" else "SKIP: no marks in CSV"
                        Store.log(ctx, "[$label] ${s.roll} $studentName [${s.section}] -> $why")
                        studentLines.append("${index + 1}. ${s.roll} $studentName: $why\n")
                        dualRow(s, "PARTIAL_SKIP", why)
                        completedCount++
                        tally(index, if (!s.formB.matches(Regex("[0-9]{13}"))) "SKIP_FORMB" else "SKIP_NO_MARKS")
                        continue
                    }
                    val sig = (s.marks.values.joinToString("|") + if (dualTerm) "|DUAL|" + secondReference[s.formB]?.marks.toString() else "").hashCode().toString()
                    if (!dry && Store.status(ctx, s.formB) == "OK:$sig") {
                        skippedCount++
                        Store.log(ctx, "[$label] ${s.roll} $studentName [${s.section}] -> SKIP: already completed")
                        studentLines.append("${index + 1}. ${s.roll} $studentName: SKIP: already completed\n")
                        dualRow(s, "PARTIAL_SKIP", "Already completed in this run configuration")
                        completedCount++
                        tally(index, "SKIP_DONE")
                        continue
                    }
                    var res = process(s, dry)
                    // Only navigation glitches that happen BEFORE anything is saved are retried (see isTransient).
                    if (!dry && !stopFlag && isTransient(res)) {
                        Store.log(ctx, "  retrying: $res")
                        Thread.sleep(300)
                        res = process(s, false)
                    }
                    // A stop, a locked screen or a disabled Accessibility service ends the step with a UI
                    // failure that says nothing about the student. It is NOT recorded as a student failure,
                    // the student keeps its previous status, and a later run re-checks the real SIS value
                    // before saving (duplicate protection).
                    if (!stopFlag && svc.isScreenLockedOrOff()) stop("screen_locked")
                    if (!stopFlag) Access.stopReasonIfBlocked(ctx)?.let { stop(it) }
                    if (stopFlag && !(res.startsWith("OK") || res.startsWith("SAME") || res.startsWith("DRY:") ||
                            res.startsWith("SKIP") || res.startsWith("CHECK"))) {
                        Store.log(ctx, "[$label] ${s.roll} [${s.section}] -> INTERRUPTED ($stopReason); not counted as a student failure")
                        break
                    }
                    Store.log(ctx, "[$label] ${s.roll} $studentName [${s.section}] -> $res")
                    studentLines.append("${index + 1}. ${s.roll} $studentName [${s.section}]: $res\n")
                    completedCount++
                    if (res == "STOP") break
                    dualRow(s, when { res.startsWith("OK: SAVED_DUAL") -> "SAVED_DUAL"; res.startsWith("SKIP") || res.startsWith("SAME") || res.startsWith("DRY") -> "PARTIAL_SKIP"; else -> "FAIL" }, res)
                    tally(index, outcomeCode(res))

                    if (dry) {
                        when {
                            res.startsWith("DRY:") || res.startsWith("SAME:") -> successCount++
                            res.startsWith("SKIP:") -> skippedCount++
                            else -> failedCount++
                        }
                        if (stopFlag) break
                        if (res.contains("SAFETY STOP")) {
                            Store.log(ctx, "DRY RUN ABORTED: unsafe navigation state; no further student opened")
                            abort = "Safety stop: could not confirm return to the SIS Search screen"; abortKind = "safety_stop"
                            break
                        }
                        // Continue after an individual error only when the next search
                        // screen is visibly confirmed. Never guess the current SIS page.
                        if (!onSearch() && !closeDryRunAndReturnToSearch()) {
                            Store.log(ctx, "DRY RUN ABORTED: Search screen not confirmed after ${s.formB}")
                            abort = "Safety stop: Search screen not confirmed"; abortKind = "safety_stop"
                            break
                        }
                        continue
                    }

                    if (dualTerm && res.contains("SAFETY STOP")) {
                        abort = "Safety stop: Search screen not confirmed"; abortKind = "safety_stop"; break
                    }
                    if (!res.startsWith("SKIP")) {
                        val kind = if (res.startsWith("SAME") || res.startsWith("OK")) kindOf() else "FAIL"
                        Store.saveRecord(ctx, s.formB, kind, anyPrior, res, detail.toString())
                    }
                    if (res.startsWith("SAME")) {
                        Store.setStatus(ctx, s.formB, "OK:$sig")
                        continue
                    }
                    if (res.startsWith("SKIP")) continue
                    if (res.startsWith("OK")) {
                        Store.setStatus(ctx, s.formB, "OK:$sig")
                        failStreak = 0
                    } else {
                        Store.setStatus(ctx, s.formB, "FAIL")
                        failStreak++
                        if (failStreak >= 3) {
                            svc.note("Stopped: 3 failures in a row. Check the Log")
                            abort = "Stopped after 3 consecutive failures"; abortKind = "consecutive_failures"
                            break
                        }
                    }
                }
                if (dualTerm) {
                    val csv = Report.dualCsv(dualRows)
                    if (!Exporter.saveText(ctx, csv, "SBA_Dual_${Exporter.stamp()}.csv"))
                        Store.log(ctx, "Dual report export failed")
                }
                if (abort != null && completedCount == 0) {
                    svc.note(abort ?: "")
                } else if (dry) {
                    val completion = if (stopFlag) "STOPPED BY USER" else if (completedCount >= total) "COMPLETED" else "PARTIAL / SAFETY STOP"
                    val report = "SBA FULL-CLASS DRY RUN\n" +
                        "Term: ${when (curTerm) { 1 -> "1st Term"; 2 -> "2nd Term"; else -> "Final Term" }}\n" +
                        "Total students: $total\n" +
                        "Successfully tested: $successCount\n" +
                        "Failed: $failedCount\n" +
                        "Skipped: $skippedCount\n" +
                        "Processed: $completedCount of $total\n" +
                        "Final status: $completion\n\n" + studentLines.toString()
                    Store.log(ctx, report)
                    try {
                        Exporter.saveText(ctx, report, "SBA_DryRun_${Exporter.stamp()}.txt")
                    } catch (e: Exception) {
                        Store.log(ctx, "Dry Run report export failed: ${e.message}")
                    }
                    svc.note("DRY RUN $completion\nTotal: $total | Tested: $successCount | Failed: $failedCount | Skipped: $skippedCount\nProcessed: $completedCount/$total\nReport saved if storage is available; see Log for student details")
                } else {
                    finish(false)
                }
            } catch (e: Exception) {
                Store.log(ctx, "CRASH: ${e.message}")
                svc.note("Error: ${e.message}")
                abort = "Runner exception: ${e.javaClass.simpleName}"; abortKind = "exception"
            }
            val reasonNow = stopReason
            val wasStopped = stopFlag && processedN < plannedTotal
            running = false
            strictNoOverwrite = false
            paused = false
            pauseRequested = false
            val deviceSide = reasonNow == "accessibility_off" || reasonNow == "screen_locked" || reasonNow == "app_interrupted" ||
                reasonNow == "device_locked" || reasonNow == "device_revoked" || reasonNow == "authorization_expired"
            val status = when {
                abort != null -> "failed"
                wasStopped && deviceSide -> "interrupted"
                wasStopped -> "stopped"
                else -> "completed"
            }
            val why: String? = when {
                abort != null -> abortKind
                wasStopped -> if (reasonNow.isEmpty()) "user_stop" else reasonNow
                else -> null
            }
            live = live?.copy(finished = true, paused = false, stage = "", status = status, updatedAt = System.currentTimeMillis())
            try {
                listener?.onFinished(
                    RunSummary(status, plannedTotal, processedN, okN, failN, skipN, reasons, failedRows, abort, why)
                )
            } catch (_: Exception) { }
        }
        t.isDaemon = true
        t.start()
        return null
    }

}
