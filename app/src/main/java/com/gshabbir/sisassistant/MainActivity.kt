package com.gshabbir.sisassistant

import android.animation.ObjectAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * SIS Assistant main screen.
 *
 * What it shows is decided by [Access], i.e. by the administrator:
 *  - first run: a step-by-step setup guide;
 *  - not authorized (locked / revoked / pending / unverified): a dedicated full-screen access page with NO controls;
 *  - authorized: Dashboard, Live Progress, Reports, Guidebook and Settings, showing only the features the
 *    administrator granted for this tablet.
 * Every action re-checks [Access] when it runs, so a stale screen can never perform a forbidden action.
 */
class MainActivity : Activity() {
    private lateinit var th: Theme
    private var tab = "home"
    private var inApp = false
    private var scroll: ScrollView? = null
    private var builtTab = ""
    private var lastKey = ""
    private var pickingSba = false
    private var sbaTerm = 1
    private val openChapters = HashSet<String>()
    private val ui = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            render(false)
            ui.postDelayed(this, 1000)
        }
    }
    private val accessListener: () -> Unit = { runOnUiThread { render(false) } }

    private val permLabels = listOf(
        Access.P_LOCAL_UPLOAD to "Local upload",
        Access.P_LOCAL_PANEL to "Local control panel"
    )

    // =========================================================================================
    // lifecycle
    // =========================================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RemoteAgent.start(applicationContext)
        DeviceLicense.checkAsync(this) { _ -> }   // registers the tablet and refreshes the "approval required" setting
        render(true)
    }

    override fun onResume() {
        super.onResume()
        Access.addListener(accessListener)
        Access.evaluate(this)
        ui.removeCallbacks(ticker)
        ui.post(ticker)
        render(true)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        Access.removeListener(accessListener)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (inApp && tab != "home") {
            tab = "home"
            render(true)
        } else {
            super.onBackPressed()
        }
    }

    private fun d(v: Int) = Ui.dp(this, v)
    private fun sp() = getSharedPreferences("setup", Context.MODE_PRIVATE)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun timeText(ms: Long): String = if (ms > 0) DateFormat.getDateTimeInstance().format(Date(ms)) else "Never"

    private fun denied(what: String) {
        toast("$what is not allowed on this tablet (administrator setting).")
        render(true)
    }

    // =========================================================================================
    // what to show
    // =========================================================================================

    private fun wizardStep(): Int {
        if (!sp().getBoolean("welcomed", false)) return 0
        if (HelperService.instance == null) return 2
        if (!sp().getBoolean("live_seen", false)) return 3
        return 5
    }

    private fun dataSig(): String {
        val sb = StringBuilder()
        sb.append(Store.totalFor(this, false)).append(',').append(Store.totalFor(this, true))
        for (sc in listOf("", "sba1", "sba2", "sba3")) {
            sb.append(',').append(Store.okCountFor(this, sc)).append('/').append(Store.failCountFor(this, sc))
        }
        val lv = HelperService.instance?.liveState()
        if (lv != null) sb.append('|').append(lv.processed).append(':').append(lv.row).append(lv.stage).append(lv.paused).append(lv.finished).append(lv.status)
        sb.append(RemoteAgent.isConnected()).append(sbaTerm)
        return sb.toString()
    }

    private fun render(force: Boolean) {
        th = Ui.theme(this)
        val level = Access.level(this)
        val acc = HelperService.instance != null
        val welcomed = sp().getBoolean("welcomed", false)
        val done = sp().getBoolean("done", false)
        val mode = when {
            !done && !welcomed -> "wizard"
            level != Access.Level.ACTIVE -> "access"
            !done -> "wizard"
            else -> "app"
        }
        inApp = mode == "app"
        val key = StringBuilder()
        key.append(mode).append(level.name).append(if (acc) "A" else "a").append(if (th.dark) "d" else "n")
        key.append(Access.ALL.joinToString("") { if (Access.can(this, it)) "1" else "0" })
        key.append(if (RemoteAgent.isRemoteLiveEnabled(this)) "L" else "l")
        if (mode == "wizard") key.append(wizardStep()).append(RemoteAgent.isConnected())
        if (mode == "app") key.append(tab).append(dataSig())
        if (!force && key.toString() == lastKey) return
        lastKey = key.toString()
        when (mode) {
            "wizard" -> buildWizard()
            "access" -> buildAccessScreen(level)
            else -> buildApp()
        }
    }

    // =========================================================================================
    // small view helpers
    // =========================================================================================

    private fun chipKind(text: String, kind: String): TextView = when (kind) {
        "ok" -> Ui.chip(this, text, th.ok, th.okBg)
        "bad" -> Ui.chip(this, text, th.bad, th.badBg)
        "warn" -> Ui.chip(this, text, th.warn, th.warnBg)
        "info" -> Ui.chip(this, text, th.info, th.infoBg)
        else -> Ui.chip(this, text, th.offInk, th.offBg)
    }

    private fun kv(parent: LinearLayout, label: String, value: View) {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(0, d(7), 0, d(7))
        r.addView(Ui.text(this, label, 13f, th.muted), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(value)
        parent.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun stat(label: String, value: String, color: Int): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.setPadding(d(10), d(8), d(10), d(8))
        c.background = Ui.round(this, th.surface2, 12)
        c.addView(Ui.text(this, value, 19f, color, true))
        c.addView(Ui.text(this, label, 11f, th.muted))
        return c
    }

    private fun statRow(parent: LinearLayout, cells: List<View>, cols: Int = 0) {
        val n = if (cols > 0) cols else cells.size
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        for (i in 0 until n) {
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (i > 0) lp.leftMargin = d(8)
            r.addView(if (i < cells.size) cells[i] else View(this), lp)
        }
        val lp2 = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp2.topMargin = d(8)
        parent.addView(r, lp2)
    }

    private fun title(parent: LinearLayout, s: String) {
        val t = Ui.text(this, s, 13f, th.muted, true)
        t.letterSpacing = 0.06f
        t.setPadding(d(4), d(18), 0, d(8))
        parent.addView(t)
    }

    private var openCard = ""

    /** A clickable card; only one is open at a time. */
    private fun fold(col: LinearLayout, key: String, name: String, body: (LinearLayout) -> Unit) {
        val open = openCard == key
        val head = addCard(col)
        head.addView(Ui.text(this, name + if (open) "   \u2212" else "   +", 16f, th.ink, true))
        head.setOnClickListener { openCard = if (open) "" else key; render(true) }
        if (open) {
            val box = LinearLayout(this)
            box.orientation = LinearLayout.VERTICAL
            col.addView(box)
            body(box)
        }
    }

    private fun addCard(parent: LinearLayout): LinearLayout {
        val c = Ui.card(this, th)
        parent.addView(c, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 6, 6, this))
        return c
    }

    private fun tile(icon: String, name: String, sub: String, tint: Int, onClick: () -> Unit): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.setPadding(d(14), d(14), d(14), d(14))
        c.background = Ui.round(this, th.surface, 18, th.line)
        c.elevation = d(2).toFloat()
        c.addView(Ui.iconBadge(this, icon, tint, th.surface2, 40))
        val t = Ui.text(this, name, 14f, th.ink, true)
        t.setPadding(0, d(10), 0, 0)
        c.addView(t)
        val s = Ui.text(this, sub, 12f, th.muted)
        s.setPadding(0, d(2), 0, 0)
        c.addView(s)
        c.setOnClickListener { onClick() }
        return c
    }

    private fun tiles(parent: LinearLayout, list: List<LinearLayout>) {
        var i = 0
        while (i < list.size) {
            val r = LinearLayout(this)
            r.orientation = LinearLayout.HORIZONTAL
            val a = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            a.rightMargin = d(6)
            r.addView(list[i], a)
            val b = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            b.leftMargin = d(6)
            if (i + 1 < list.size) r.addView(list[i + 1], b) else r.addView(View(this), b)
            val rp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            rp.bottomMargin = d(12)
            parent.addView(r, rp)
            i += 2
        }
    }

    // =========================================================================================
    // the app (authorized and set up)
    // =========================================================================================

    private fun buildApp() {
        val keep = if (builtTab == tab) (scroll?.scrollY ?: 0) else 0
        builtTab = tab
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(th.bg)
        root.addView(header())
        root.addView(goldLine(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, d(2)))
        root.addView(duroodBanner())
        val body = ScrollView(this)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(d(16), d(6), d(16), d(20))
        when (tab) {
            "live" -> homeContent(col)
            "reports" -> reportsContent(col)
            "guide" -> guideContent(col)
            "verify" -> verifyContent(col)
            "actions" -> actionsContent(col)
            "settings" -> settingsContent(col)
            "results" -> { title(col, "RESULTS CARDS"); lockedFeatureContent(col, "Results Cards") }
            else -> homeContent(col)
        }
        body.addView(col)
        scroll = body
        val page: View = if (tab == "results" && Access.can(this, Access.P_LOCAL_PANEL)) resultCards() else body
        root.addView(page, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bottomNav())
        setContentView(root)
        body.post { body.scrollTo(0, keep) }
    }

    private fun header(): View {
        val h = LinearLayout(this)
        h.orientation = LinearLayout.VERTICAL
        h.setPadding(d(16), d(12), d(16), d(12))
        val g = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xFF0B1B3F.toInt(), 0xFF173A7A.toInt()))
        h.background = g
        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        top.addView(Ui.iconBadge(this, "shield", Color.WHITE, 0x33FFFFFF, 40))
        val mid = LinearLayout(this)
        mid.orientation = LinearLayout.VERTICAL
        mid.setPadding(d(12), 0, d(8), 0)
        mid.orientation = LinearLayout.HORIZONTAL
        mid.gravity = Gravity.CENTER_VERTICAL
        mid.addView(Ui.text(this, "SIS Assistant", 18f, Color.WHITE, true))
        val dot = Ui.text(this, "  \u25CF", 16f, if (RemoteAgent.isConnected()) 0xFF22C55E.toInt() else 0xFFEF4444.toInt())
        dot.contentDescription = if (RemoteAgent.isConnected()) "Connected" else "Offline"
        mid.addView(dot)
        top.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun hbtn(icon: String, go: String) {
            val b = LinearLayout(this)
            b.gravity = Gravity.CENTER
            b.background = Ui.round(this, 0x26FFFFFF, 12)
            b.addView(IconView(this, icon, Color.WHITE), LinearLayout.LayoutParams(d(22), d(22)))
            b.setOnClickListener { tab = go; render(true) }
            val lp = LinearLayout.LayoutParams(d(40), d(40))
            lp.leftMargin = d(8)
            top.addView(b, lp)
        }
        hbtn("book", "guide")
        hbtn("gear", "settings")
        h.addView(top)
        val chips = LinearLayout(this)
        chips.orientation = LinearLayout.HORIZONTAL
        chips.setPadding(0, d(10), 0, 0)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.leftMargin = d(8)
        chips.addView(Ui.chip(this, "Authorization: " + Access.statusWord(Access.level(this)), 0xFFFDE68A.toInt(), 0x26FFFFFF))
        val remote = if (!Access.isActive(this)) "Unavailable" else if (HelperService.instance?.isRunnerBusy() == true) "Busy" else "Ready"
        chips.addView(Ui.chip(this, "Remote Management: " + remote, 0xFFFDE68A.toInt(), 0x26FFFFFF), lp)
        h.addView(chips)
        return h
    }

    // ---------------------------------------------------------------- Durood banner
    private var duroodAnim: ObjectAnimator? = null
    private val duroodText = "\u0635\u0644\u0651\u0649 \u0627\u0644\u0644\u0651\u0647 \u0639\u0644\u064A\u0647 \u0648\u0622\u0644\u0647 \u0648\u0633\u0644\u0651\u0645" +
        "    \u2014    " +
        "\u0635\u0644\u0651\u0649 \u0627\u0644\u0644\u0651\u0647 \u0639\u0644\u064A\u0647 \u0648\u0622\u0644\u0647 \u0648\u0633\u0644\u0651\u0645"

    /** A hairline gold divider, right under the header. */
    private fun goldLine(): View {
        val v = View(this)
        v.setBackgroundColor(0xFFD4AF37.toInt())
        return v
    }

    /** Always-on Durood Sharif banner. Keeps blinking softly, on every tab, whatever the device's permissions are. */
    private fun duroodBanner(): View {
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.gravity = Gravity.CENTER
        wrap.setPadding(d(10), d(7), d(10), d(7))
        val bg = GradientDrawable()
        bg.setColor(if (th.dark) 0xFF0F2A1C.toInt() else 0xFFE7F6EA.toInt())
        bg.setStroke(d(1), 0xFFD4AF37.toInt())
        wrap.background = bg
        val t = Ui.text(this, duroodText, 15f, if (th.dark) 0xFF8FE3A8.toInt() else 0xFF145A24.toInt(), true)
        t.gravity = Gravity.CENTER
        t.maxLines = 1
        wrap.addView(t)
        duroodAnim?.cancel()
        duroodAnim = ObjectAnimator.ofFloat(t, "alpha", 1f, 0.25f).apply {
            duration = 1100
            repeatMode = ObjectAnimator.REVERSE
            repeatCount = ObjectAnimator.INFINITE
            start()
        }
        return wrap
    }

    /** Shown instead of a tab's real content when the administrator has not granted it for this tablet. */
    private fun lockedFeatureContent(col: LinearLayout, name: String) {
        val c = addCard(col)
        c.gravity = Gravity.CENTER_HORIZONTAL
        c.addView(Ui.iconBadge(this, "lock", th.warn, th.warnBg, 56))
        val t = Ui.text(this, name, 16f, th.ink, true)
        t.gravity = Gravity.CENTER
        t.setPadding(0, d(14), 0, d(6))
        c.addView(t)
        val m = Ui.text(this, "Active only after Purchased", 16f, 0xFFB8860B.toInt(), true)
        m.gravity = Gravity.CENTER
        m.letterSpacing = 0.03f
        c.addView(m)
        val sub = Ui.text(this, "Ask the administrator to enable this feature for this tablet.", 12f, th.muted)
        sub.gravity = Gravity.CENTER
        sub.setPadding(0, d(6), 0, 0)
        c.addView(sub)
    }

    private fun bottomNav(): View {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.background = Ui.round(this, th.surface, 0, th.line)
        bar.elevation = d(8).toFloat()
        val items = listOf(
            Triple("home", "Dashboard", "grid"), 
            Triple("actions", "Action", "play"), Triple("verify", "Verification", "check"), Triple("reports", "Reports", "report"), Triple("results", "Results Cards", "report"), Triple("settings", "Settings", "gear")
        )
        for ((k, label, icon) in items) {
            val sel = tab == k
            val item = LinearLayout(this)
            item.orientation = LinearLayout.VERTICAL
            item.gravity = Gravity.CENTER
            item.setPadding(0, d(8), 0, d(8))
            val color = if (sel) th.pri else th.muted
            item.addView(IconView(this, icon, color), LinearLayout.LayoutParams(d(24), d(24)))
            val t = Ui.text(this, label, 10f, color, sel)
            t.gravity = Gravity.CENTER
            t.maxLines = 1
            item.addView(t)
            item.setOnClickListener { tab = k; render(true) }
            bar.addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        return bar
    }

    // ---------------------------------------------------------------- Dashboard
    private fun homeContent(col: LinearLayout) {
        // progress and run controls appear on the dashboard only when there is a job
        if (HelperService.instance?.liveState() != null) liveContent(col)
        if (HelperService.instance == null) {
            val w = addCard(col)
            w.addView(Ui.text(this, "Accessibility service is OFF", 15f, th.warn, true))
            w.addView(Ui.text(this, "Marks cannot be entered until it is turned on. Android requires you to approve it yourself.", 13f, th.muted))
            w.addView(Ui.button(this, "Enable Accessibility", th) { openAccessibility() }, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 10, 0, this))
        }

        fold(col, "device", "Device status") { box ->
        val ds = addCard(box)
        val level = Access.level(this)
        kv(ds, "Device status", chipKind(Access.statusWord(level), if (level == Access.Level.ACTIVE) "ok" else "bad"))
        kv(ds, "Accessibility", chipKind(if (HelperService.instance != null) "Enabled" else "Disabled", if (HelperService.instance != null) "ok" else "bad"))
        kv(ds, "Last synchronization", Ui.text(this, timeText(Access.lastSyncMs(this)), 13f, th.ink))
        val allowed = Access.ALL.count { Access.granted(this, it) }
        kv(ds, "Administrator permissions", if (Access.permissionsSet(this)) chipKind("$allowed of ${Access.ALL.size} allowed", "info") else chipKind("Not set yet", "warn"))
        }

        val lv = HelperService.instance?.liveState()
        if (lv != null && !lv.finished) {
            title(col, "RUNNING NOW")
            val c = addCard(col)
            c.addView(Ui.text(this, lv.label + (if (lv.dry) "  \u00B7  Dry run" else "  \u00B7  Live"), 15f, th.ink, true))
            val pct = if (lv.total > 0) lv.processed * 100 / lv.total else 0
            val bar = BarView(this, th)
            bar.set(pct, if (lv.paused) th.warn else th.info, !lv.paused)
            c.addView(bar, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, d(12), 10, 6, this))
            c.addView(Ui.text(this, "${lv.processed} / ${lv.total} students  \u00B7  $pct%" + (if (lv.paused) "  \u00B7  Paused" else ""), 13f, th.muted))
            c.setOnClickListener { tab = "home"; render(true) }
        }

        title(col, "PROCESSING OVERVIEW")
        fold(col, "monthly", "Monthly Test") { overviewCard(it, "Monthly Test", "", "report") }
        fold(col, "sba", "SBA Test") { box ->
        val sbaCard = overviewCard(box, "SBA", "sba$sbaTerm", "grid")
        val seg = LinearLayout(this)
        seg.orientation = LinearLayout.HORIZONTAL
        val names = listOf("Dual Term", "2nd Term", "Final Term")
        for (i in 1..3) {
            val on = sbaTerm == i
            val b = Ui.text(this, names[i - 1], 13f, if (on) th.priInk else th.ink, on)
            b.gravity = Gravity.CENTER
            b.setPadding(0, d(8), 0, d(8))
            b.background = Ui.round(this, if (on) th.pri else th.surface2, 12)
            b.setOnClickListener { sbaTerm = i; render(true) }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (i > 1) lp.leftMargin = d(6)
            seg.addView(b, lp)
        }
        sbaCard.addView(seg, 1, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8, 4, this))
        }

        quickActions(col)
    }

    private fun overviewCard(col: LinearLayout, name: String, scope: String, icon: String): LinearLayout {
        val o = Store.overviewFor(this, scope)
        val pct = if (o.total > 0) o.processed * 100 / o.total else 0
        val c = addCard(col)
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(Ui.iconBadge(this, icon, th.pri, th.infoBg, 36))
        val nm = Ui.text(this, name, 16f, th.ink, true)
        nm.setPadding(d(10), 0, 0, 0)
        head.addView(nm, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(chipKind("$pct%", if (pct >= 100) "ok" else "info"))
        c.addView(head)
        if (o.total == 0) {
            val t = Ui.text(this, "No CSV imported yet", 13f, th.muted)
            t.setPadding(0, d(10), 0, d(4))
            c.addView(t)
        } else {
            val bar = BarView(this, th)
            bar.set(pct, if (pct >= 100) th.ok else th.info, false)
            c.addView(bar, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, d(10), 12, 2, this))
            c.addView(Ui.text(this, "${o.processed} / ${o.total} students processed", 12f, th.muted))
        }
        statRow(c, listOf(stat("Total", "${o.total}", th.ink), stat("Processed", "${o.processed}", th.ink), stat("Remaining", "${o.remaining}", th.ink), stat("Pending", "${o.pending}", th.warn)))
        statRow(c, listOf(stat("Successful", "${o.successful}", th.ok), stat("Already entered", "${o.alreadyEntered}", th.info), stat("Failed", "${o.failed}", th.bad)), 4)
        return c
    }

    private fun quickActions(col: LinearLayout) {
        val rep = ArrayList<LinearLayout>()
        if (Access.can(this, Access.P_SAVE_REPORT)) rep.add(tile("save", "Save report", "Export to Downloads", th.pri) { saveReportFlow() })
        rep.add(tile("report", "Reports", "Summary per tab", th.pri) { tab = "reports"; render(true) })
        title(col, "REPORTS")
        tiles(col, rep)


    }

    // ---------------------------------------------------------------- Live progress
    private fun liveContent(col: LinearLayout) {
        title(col, "LIVE PROGRESS")
        val svc = HelperService.instance
        val lv = svc?.liveState()
        val c = addCard(col)
        if (svc == null || lv == null) {
            c.addView(Ui.text(this, "No job has run yet", 16f, th.ink, true))
            c.addView(Ui.text(this, "When a job starts, its progress appears here in real time. Open the Guidebook if you are not sure how to start one.", 13f, th.muted))
            return
        }
        val pct = if (lv.total > 0) lv.processed * 100 / lv.total else 0
        val running = !lv.finished
        val (statusText, kind) = when {
            running && lv.paused -> "Paused" to "warn"
            running -> "Running" to "info"
            lv.status == "completed" -> "Completed" to "ok"
            lv.status == "stopped" -> "Stopped" to "warn"
            lv.status == "interrupted" -> "Interrupted" to "bad"
            else -> "Failed" to "bad"
        }
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(Ui.text(this, lv.label, 17f, th.ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(chipKind(if (lv.dry) "DRY RUN" else "LIVE", if (lv.dry) "info" else "warn"))
        val sl = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        sl.leftMargin = d(6)
        head.addView(chipKind(statusText, kind), sl)
        c.addView(head)
        c.addView(Ui.text(this, "${lv.processed} / ${lv.total} students", 22f, th.ink, true), Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 10, 0, this))
        val bar = BarView(this, th)
        bar.set(pct, when (kind) { "ok" -> th.ok; "warn" -> th.warn; "bad" -> th.bad; else -> th.info }, running && !lv.paused)
        c.addView(bar, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, d(14), 8, 6, this))
        c.addView(Ui.text(this, "$pct% completed", 13f, th.muted))

        if (running && lv.row > 0) {
            val cs = addCard(col)
            cs.addView(Ui.text(this, "CURRENT STUDENT", 11f, th.muted, true))
            cs.addView(Ui.text(this, "#${lv.row} of ${lv.total}", 13f, th.info, true), Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 0, this))
            cs.addView(Ui.text(this, lv.name.ifBlank { "\u2026" }, 18f, th.ink, true))
            if (lv.roll.isNotBlank()) cs.addView(Ui.text(this, "Roll " + lv.roll, 13f, th.muted))
            val stg = RemoteAgent.stageLabel(lv.stage)
            cs.addView(Ui.text(this, if (stg.isNotEmpty()) stg else "Working\u2026", 14f, th.pri, true), Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8, 0, this))
            cs.addView(Ui.text(this, "Last update " + DateFormat.getTimeInstance().format(Date(lv.updatedAt)), 12f, th.muted))
        }

        val st = addCard(col)
        statRow(st, listOf(stat("Successful", "${maxOf(lv.ok - lv.same, 0)}", th.ok), stat("Already entered", "${lv.same}", th.info), stat("Failed", "${lv.failed}", th.bad)))
        statRow(st, listOf(stat("Skipped", "${lv.skipped}", th.warn), stat("Remaining", "${maxOf(lv.total - lv.processed, 0)}", th.ink), stat("Started", DateFormat.getTimeInstance().format(Date(lv.startedAt)), th.ink)))

        if (running) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            if (Access.can(this, Access.P_LOCAL_PANEL)) {
                val pb = Ui.button(this, if (lv.paused) "Resume" else "Pause", th, false) {
                    if (lv.paused) svc.requestResume() else svc.requestPause()
                    render(true)
                }
                row.addView(pb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            val sb = Ui.button(this, "Stop", th, true) { svc.requestStop("local_stop"); render(true) }
            sb.background = Ui.round(this, th.bad, 14)
            sb.setTextColor(Color.WHITE)
            val slp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (row.childCount > 0) slp.leftMargin = d(10)
            row.addView(sb, slp)
            col.addView(row, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 8, 0, this))
        }
    }

    // ---------------------------------------------------------------- Action
    private var actionTerm = 1
    private var actionOverwrite = false
    private var monthlyOverwrite = false

    // ---------------------------------------------------------------- Student list (local)
    private var studentCsv: String? = null
    private var studentStatus = ""
    private var classFrom = 0
    private var classTo = StudentList.classes.lastIndex

    private fun studentListCard(col: LinearLayout) {
        val c = addCard(col)
        c.addView(Ui.text(this, "Student list from SIS (PDF)", 15f, th.pri, true))
        fun picker(label: String, value: Int, set: (Int) -> Unit) {
            c.addView(Ui.button(this, "$label: ${StudentList.classes[value]}", th) {
                AlertDialog.Builder(this).setTitle(label)
                    .setItems(StudentList.classes.toTypedArray()) { _, i -> set(i); render(true) }.show()
            })
        }
        picker("From class", classFrom) { classFrom = it; if (classTo < it) classTo = it }
        picker("To class", classTo) { classTo = it; if (classFrom > it) classFrom = it }
        c.addView(Ui.button(this, "Get from tablet", th) { getStudents() })
        if (studentStatus.isNotEmpty()) c.addView(Ui.text(this, studentStatus, 13f, th.muted))
        if (studentCsv != null) c.addView(Ui.button(this, "Save CSV", th) {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/csv").putExtra(Intent.EXTRA_TITLE, "students.csv"), 42)
        })
    }

    private fun getStudents() {
        val svc = HelperService.instance
        if (svc == null) { toast("Turn Accessibility ON first"); return }
        if (svc.isRunnerBusy()) { toast("Wait for the current job"); return }
        val from = classFrom
        val to = classTo
        studentCsv = null
        studentStatus = "Reading list from SIS..."
        render(true)
        Thread {
            var csv: String? = null
            val msg = try {
                val r = StudentList.fetch(svc, from, to)
                csv = r.csv
                "${r.count} students ready. Tap Save CSV."
            } catch (e: Exception) { "Failed: " + e.message }
            runOnUiThread {
                studentCsv = csv
                studentStatus = msg
                toast(msg)
                render(true)
            }
        }.start()
    }

    // ---------------------------------------------------------------- Result cards
    private var cards: android.webkit.WebView? = null
    private var fileCallback: android.webkit.ValueCallback<Array<android.net.Uri>>? = null

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun resultCards(): View {
        cards?.let { (it.parent as? ViewGroup)?.removeView(it); return it }
        val w = android.webkit.WebView(this)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun print() = runOnUiThread {
                val manager = getSystemService(Context.PRINT_SERVICE) as android.print.PrintManager
                manager.print("Result cards", w.createPrintDocumentAdapter("Result cards"), null)
            }
        }, "AndroidPrint")
        w.webViewClient = object : android.webkit.WebViewClient() {
            override fun onPageFinished(view: android.webkit.WebView, url: String) {
                view.evaluateJavascript("window.print=function(){AndroidPrint.print()};", null)
            }
        }
        w.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onShowFileChooser(view: android.webkit.WebView, callback: android.webkit.ValueCallback<Array<android.net.Uri>>, params: android.webkit.WebChromeClient.FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val image = params.acceptTypes.any { it.startsWith("image") }
                startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(if (image) "image/*" else "*/*"), 41)
                return true
            }
        }
        w.loadUrl("file:///android_asset/result-cards.html")
        cards = w
        return w
    }

    private fun actionsContent(col: LinearLayout) {
        title(col, "ACTION")
        if (!Access.can(this, Access.P_LOCAL_PANEL)) {
            lockedFeatureContent(col, "Action")
            return
        }
        studentListCard(col)
        fold(col, "asba", "SBA") { box ->
            val c = addCard(box)
            val names = listOf("Dual Term", "2nd Term", "Final Term")
            for (i in 1..3) c.addView(Ui.button(this, (if (actionTerm == i) "\u25CF " else "") + names[i - 1], th, actionTerm == i) {
                actionTerm = i; actionOverwrite = false; render(true)
            })
            c.addView(Ui.button(this, "Overwrite: " + if (actionOverwrite) "ON" else "OFF", th, false) { actionOverwrite = !actionOverwrite; render(true) })
            runButtons(c, 2, names[actionTerm - 1])
        }
        fold(col, "amonthly", "Monthly Test") { box ->
            val c = addCard(box)
            c.addView(Ui.button(this, "Overwrite: " + if (monthlyOverwrite) "ON" else "OFF", th, false) { monthlyOverwrite = !monthlyOverwrite; render(true) })
            runButtons(c, 1, "Monthly Test")
        }
    }

    private fun runButtons(c: LinearLayout, panelTab: Int, label: String) {
        val overwrite = if (panelTab == 2) actionOverwrite else monthlyOverwrite
        fun go(dry: Boolean, limit: Int, failedOnly: Boolean) {
            val svc = HelperService.instance
            if (svc == null) { toast("Enable Accessibility first"); return }
            val error = svc.appRun(panelTab, actionTerm, dry, limit, failedOnly, overwrite)
            if (error != null) toast(error) else { tab = "home"; render(true) }
        }
        fun confirm(what: String, limit: Int, failedOnly: Boolean) {
            AlertDialog.Builder(this).setTitle("Upload marks to SIS?")
                .setMessage("$label: $what. Overwrite is ${if (overwrite) "ON" else "OFF"}.")
                .setPositiveButton("Start") { _, _ -> go(false, limit, failedOnly) }
                .setNegativeButton("Cancel", null).show()
        }
        c.addView(Ui.button(this, "Dry Run", th, false) { go(true, 0, false) })
        c.addView(Ui.button(this, "Run 5", th) { confirm("first 5 students", 5, false) })
        c.addView(Ui.button(this, "Run All", th) { confirm("all students", 0, false) })
        c.addView(Ui.button(this, "Rerun Failed", th, false) { confirm("failed students", 0, true) })
        c.addView(Ui.button(this, "Stop", th, false) { HelperService.instance?.requestStop("local_stop"); render(true) })
    }

    // ---------------------------------------------------------------- Verification
    private fun verifyContent(col: LinearLayout) {
        title(col, "VERIFICATION")
        if (!Access.can(this, Access.P_LOCAL_PANEL)) {
            lockedFeatureContent(col, "Verification")
            return
        }
        fold(col, "vmonthly", "Monthly Test Verification") { box ->
        val verify = addCard(box)
        verify.addView(Ui.text(this, "Monthly Test Verification", 16f, th.ink, true))
        val saved = Verification.records(this).length()
        val total = Verification.master(this).length()
        verify.addView(Ui.text(this, "$saved / $total records saved · Read-only SIS report", 12f, th.muted))
        fun startVerify(limit: Int) {
            val svc = HelperService.instance
            if (svc == null) { toast("Enable Accessibility first"); return }
            val error = svc.startVerification(limit)
            if (error != null) toast(error) else { tab = "home"; render(true) }
        }
        if (Access.can(this, Access.P_LOCAL_UPLOAD)) {
            verify.addView(Ui.button(this, "Import CSV / Excel", th, false) {
                if (HelperService.instance?.isRunnerBusy() == true) toast("Wait for the current job")
                else {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
                    startActivityForResult(intent, 42)
                }
            })
        }
        if (Access.can(this, Access.P_SAVE_REPORT)) {
            verify.addView(Ui.button(this, "Verify first 5 students", th) { startVerify(5) })
            verify.addView(Ui.button(this, "Start / Resume full verification", th) { startVerify(0) })
            verify.addView(Ui.button(this, "Export verification Excel", th, false) {
                if (HelperService.instance?.isRunnerBusy() == true) toast("Wait for the current job")
                else toast(if (Verification.export(this, "exported")) "Saved in Downloads/SISHelper" else "Export failed")
            })
            verify.addView(Ui.button(this, "Clear verification progress", th, false) {
                if (HelperService.instance?.isRunnerBusy() == true) toast("Wait for the current job")
                else AlertDialog.Builder(this).setTitle("Clear verification progress?")
                    .setMessage("Only local verification results will be cleared. SIS is not changed.")
                    .setPositiveButton("Clear") { _, _ -> Verification.clear(this); render(true) }
                    .setNegativeButton("Cancel", null).show()
            })
        }
        }
        fold(col, "vsba", "SBA Test Verification") { box ->
        val sbaCard = addCard(box)
        sbaCard.addView(Ui.text(this, "SBA Verification (1st + 2nd Term)", 16f, th.ink, true))
        val sbaList = SbaVerification.students(this)
        val sbaDone = sbaList.count { SbaVerification.get(this, it)?.optString("status") == "READ" }
        sbaCard.addView(Ui.text(this, "$sbaDone / ${sbaList.size} records read · Read-only, nothing is submitted", 12f, th.muted))
        fun startSba(limit: Int) {
            val svc = HelperService.instance
            if (svc == null) { toast("Enable Accessibility first"); return }
            val error = svc.startSbaVerification(limit)
            if (error != null) toast(error) else { tab = "home"; render(true) }
        }
        if (Access.can(this, Access.P_LOCAL_UPLOAD)) {
            sbaCard.addView(Ui.button(this, "Import CSV / Excel", th, false) {
                if (HelperService.instance?.isRunnerBusy() == true) toast("Wait for the current job")
                else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, 44)
            })
        }
        if (Access.can(this, Access.P_SAVE_REPORT)) {
            sbaCard.addView(Ui.button(this, "Verify first 5 students", th) { startSba(5) })
            sbaCard.addView(Ui.button(this, "Start / Resume full verification", th) { startSba(0) })
            sbaCard.addView(Ui.button(this, "Export verification Excel", th, false) {
                if (HelperService.instance?.isRunnerBusy() == true) toast("Wait for the current job")
                else toast(if (SbaVerification.export(this)) "Saved in Downloads/SISHelper" else "Export failed")
            })
            sbaCard.addView(Ui.button(this, "Clear verification progress", th, false) {
                if (HelperService.instance?.isRunnerBusy() == true) toast("Wait for the current job")
                else { SbaVerification.clear(this); render(true) }
            })
        }
        }
    }

    // ---------------------------------------------------------------- Reports
    private fun reportsContent(col: LinearLayout) {
        title(col, "REPORTS")
        val scopes = listOf("" to "Monthly Test", "sba1" to "SBA - 1st Term", "sba2" to "SBA - 2nd Term", "sba3" to "SBA - Final Term")
        for ((sc, label) in scopes) {
            val o = Store.overviewFor(this, sc)
            val c = addCard(col)
            val pct = if (o.total > 0) o.processed * 100 / o.total else 0
            val head = LinearLayout(this)
            head.orientation = LinearLayout.HORIZONTAL
            head.gravity = Gravity.CENTER_VERTICAL
            head.addView(Ui.text(this, label, 15f, th.ink, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            head.addView(chipKind("$pct%", if (pct >= 100) "ok" else "info"))
            c.addView(head)
            c.addView(Ui.text(this, "Successful ${o.successful}  \u00B7  Already entered ${o.alreadyEntered}  \u00B7  Failed ${o.failed}  \u00B7  Pending ${o.pending}  \u00B7  Total ${o.total}", 12f, th.muted), Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 6, 0, this))
        }
        if (Access.can(this, Access.P_SAVE_REPORT)) {
            col.addView(Ui.button(this, "Save report", th) { saveReportFlow() }, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 10, 0, this))
            col.addView(Ui.text(this, "Saved as a CSV file in Downloads, inside SISHelper.", 12f, th.muted), Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 6, 0, this))
        } else {
            col.addView(Ui.text(this, "Saving reports is not enabled for this tablet.", 13f, th.muted), Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 10, 0, this))
        }
    }

    private fun saveReportFlow() {
        if (!Access.can(this, Access.P_SAVE_REPORT)) { denied("Saving reports"); return }
        if (HelperService.instance?.isRunnerBusy() == true) { toast("Wait until the running job finishes, then save the report."); return }
        val items = arrayOf("Monthly Test", "SBA - 1st Term", "SBA - 2nd Term", "SBA - Final Term")
        val scopes = arrayOf("", "sba1", "sba2", "sba3")
        AlertDialog.Builder(this)
            .setTitle("Save which report?")
            .setItems(items) { _, which ->
                val old = Store.scope
                Store.scope = scopes[which]
                val text = try { Report.build(this) } finally { Store.scope = old }
                val tag = if (scopes[which].isEmpty()) "monthly" else scopes[which]
                val ok = Exporter.saveText(this, text, "sis_report_" + tag + "_" + Exporter.stamp() + ".csv")
                toast(if (ok) "Report for \"" + items[which] + "\" saved in Downloads/SISHelper" else "Could not save the report")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun resetFlow() {
        if (!Access.can(this, Access.P_RESET)) { denied("Resetting progress"); return }
        val items = arrayOf("Monthly Test", "SBA - 1st Term", "SBA - 2nd Term", "SBA - Final Term")
        val scopes = arrayOf("", "sba1", "sba2", "sba3")
        AlertDialog.Builder(this)
            .setTitle("Reset which progress?")
            .setItems(items) { _, which ->
                AlertDialog.Builder(this)
                    .setMessage("All OK/FAIL progress and records for \"" + items[which] + "\" will be cleared. Continue?")
                    .setPositiveButton("Yes") { _, _ -> Store.resetProgress(this, scopes[which]); render(true) }
                    .setNegativeButton("No", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------------------------------------------------------- Guidebook
    private fun guideContent(col: LinearLayout) {
        title(col, "GUIDEBOOK")
        val q = EditText(this)
        q.hint = "Search the guide"
        q.setSingleLine(true)
        q.inputType = InputType.TYPE_CLASS_TEXT
        q.textSize = 15f
        q.setTextColor(th.ink)
        q.setHintTextColor(th.muted)
        q.setPadding(d(14), d(10), d(14), d(10))
        q.background = Ui.round(this, th.surface, 14, th.line)
        col.addView(q, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 8, this))
        val list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        col.addView(list)

        fun fill() {
            list.removeAllViews()
            val s = q.text.toString().trim().lowercase()
            var shown = 0
            for (ch in Guide.chapters) {
                val hit = s.isEmpty() || ch.title.lowercase().contains(s) || ch.intro.lowercase().contains(s) || ch.steps.any { it.lowercase().contains(s) }
                if (!hit) continue
                shown++
                val open = s.isNotEmpty() || openChapters.contains(ch.title)
                val c = Ui.card(this, th)
                val head = LinearLayout(this)
                head.orientation = LinearLayout.HORIZONTAL
                head.gravity = Gravity.CENTER_VERTICAL
                head.addView(Ui.iconBadge(this, ch.icon, th.pri, th.infoBg, 34))
                val tt = Ui.text(this, ch.title, 15f, th.ink, true)
                tt.setPadding(d(10), 0, 0, 0)
                head.addView(tt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                head.addView(Ui.text(this, if (open) "\u2212" else "+", 22f, th.muted, true))
                c.addView(head)
                if (open) {
                    c.addView(Ui.text(this, ch.intro, 13f, th.muted), Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 10, 4, this))
                    for ((i, step) in ch.steps.withIndex()) {
                        val r = LinearLayout(this)
                        r.orientation = LinearLayout.HORIZONTAL
                        val n = Ui.text(this, "${i + 1}", 12f, th.priInk, true)
                        n.gravity = Gravity.CENTER
                        n.background = Ui.round(this, th.pri, 12)
                        r.addView(n, LinearLayout.LayoutParams(d(24), d(24)))
                        val st = Ui.text(this, step, 14f, th.ink)
                        st.setPadding(d(10), 0, 0, 0)
                        r.addView(st, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        c.addView(r, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 5, 5, this))
                    }
                }
                head.setOnClickListener {
                    if (openChapters.contains(ch.title)) openChapters.remove(ch.title) else openChapters.add(ch.title)
                    fill()
                }
                list.addView(c, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 6, 6, this))
            }
            if (shown == 0) list.addView(Ui.text(this, "Nothing matches your search.", 14f, th.muted), Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 10, 0, this))
        }
        q.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(e: Editable?) { fill() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        fill()
    }

    // ---------------------------------------------------------------- Settings
    private fun settingsContent(col: LinearLayout) {
        val setup = ArrayList<LinearLayout>()
        if (Access.can(this, Access.P_LOCAL_UPLOAD)) setup.add(tile("import", "Monthly Test CSV", "Import students and marks", th.pri) {
            if (Access.can(this, Access.P_LOCAL_UPLOAD)) pickCsv(false) else denied("Monthly Test CSV import")
        })
        if (Access.can(this, Access.P_LOCAL_UPLOAD)) setup.add(tile("import", "Import SBA 1st Term", "Import students and marks", th.pri) {
            if (Access.can(this, Access.P_LOCAL_UPLOAD)) pickCsv(true) else denied("SBA CSV import")
        })
        if (Access.can(this, Access.P_LOCAL_UPLOAD)) setup.add(tile("import", "Import SBA 2nd Term", "Separate dual-term reference", th.pri) {
            if (HelperService.instance?.isRunnerBusy() == true) toast("Wait for the current job")
            else {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                startActivityForResult(i, 43)
            }
        })
        setup.add(tile("person", "Accessibility", if (HelperService.instance != null) "Enabled" else "Tap to enable", th.pri) { openAccessibility() })
        val dev = ArrayList<LinearLayout>()
        if (setup.size == 1) dev.add(setup[0]) else { title(col, "SETUP"); tiles(col, setup) }

        title(col, "MONTHLY TEST FEEDING")
        val autoYear = Calendar.getInstance().get(Calendar.YEAR).toString()
        val autoMonth = SimpleDateFormat("MMMM", Locale.ENGLISH).format(Date())
        val mtCard = addCard(col)
        kv(mtCard, "Year used", Ui.text(this, Store.testYearOverride(this) ?: "$autoYear (auto)", 13f, th.ink, true))
        kv(mtCard, "Month used", Ui.text(this, Store.testMonthOverride(this) ?: "$autoMonth (auto)", 13f, th.ink, true))
        val note = Ui.text(this, "Left on \u201Cauto\u201D this follows the tablet's own date. Right after the calendar year changes, SIS may still file the test under the old year \u2014 set it manually here until SIS opens the new year/month.", 12f, th.muted)
        note.setPadding(0, d(6), 0, d(2))
        mtCard.addView(note)
        col.addView(tile("gear", "Set Monthly Test Year/Month", "Override what SIS Assistant selects", th.pri) { monthlyTestOverrideFlow() },
            Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 10, this))
        dev.add(tile("shield", "Access status", "Check with the server", th.pri) {
            toast("Checking\u2026")
            RemoteAgent.checkNow { m -> runOnUiThread { toast(m); render(true) } }
        })
        if (Access.can(this, Access.P_RESET)) dev.add(tile("reset", "Reset progress", "Clear saved results", th.bad) { resetFlow() })
        title(col, "DEVICE MANAGEMENT")
        val devRow = LinearLayout(this)
        dev.forEachIndexed { i, t ->
            t.setPadding(d(10), d(12), d(10), d(12))
            val p = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            if (i > 0) p.leftMargin = d(8)
            devRow.addView(t, p)
        }
        col.addView(devRow, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 12, this))

        title(col, "THIS DEVICE")
        val dc = addCard(col)
        kv(dc, "Device", Ui.text(this, Build.MODEL ?: "Android tablet", 13f, th.ink, true))
        kv(dc, "Device ID", Ui.text(this, DeviceLicense.deviceId(this).ifBlank { "unknown" }, 12f, th.ink))
        kv(dc, "Status", chipKind(Access.statusWord(Access.level(this)), if (Access.isActive(this)) "ok" else "bad"))
        kv(dc, "Last synchronization", Ui.text(this, timeText(Access.lastSyncMs(this)), 12f, th.ink))
        kv(dc, "Offline lease", Ui.text(this, "${Access.leaseHours(this)} hours", 13f, th.ink))
        kv(dc, "App version", Ui.text(this, DeviceLicense.appVersion(this), 13f, th.ink))

        title(col, "ADMINISTRATOR CONTROLS")
        val pc = addCard(col)
        
        for ((k, label) in permLabels) {
            val on = Access.granted(this, k)
            kv(pc, label, chipKind(if (on) "Allowed" else "Not allowed", if (on) "ok" else "off"))
        }

        title(col, "ACTIONS")
        val actions = ArrayList<LinearLayout>()
        if (Access.can(this, Access.P_FLOAT)) actions.add(tile("panel", "Floating panel", "Show over SIS", th.pri) {
            val svc = HelperService.instance
            if (svc != null) svc.reopenPanel() else toast("First enable SIS Assistant in Accessibility settings")
        })
        actions.add(tile("shield", "Check access", "Ask the server now", th.pri) {
            toast("Checking\u2026")
            RemoteAgent.checkNow { m -> runOnUiThread { toast(m); render(true) } }
        })
        actions.add(tile("play", "Setup guide", "Run the first-time setup again", th.pri) {
            sp().edit().putBoolean("done", false).putBoolean("welcomed", false).putBoolean("live_seen", false).putBoolean("local_seen", false).apply()
            render(true)
        })
        val oneLine = LinearLayout(this)
        oneLine.orientation = LinearLayout.HORIZONTAL
        for ((i, t) in actions.withIndex()) {
            val p = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            if (i > 0) p.leftMargin = d(8)
            oneLine.addView(t, p)
        }
        col.addView(oneLine, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 12, this))
    }

    // =========================================================================================
    // actions
    // =========================================================================================

    private fun monthlyTestOverrideFlow() {
        val yearBox = EditText(this)
        yearBox.hint = "e.g. 2026"
        yearBox.inputType = InputType.TYPE_CLASS_NUMBER
        yearBox.setText(Store.testYearOverride(this) ?: "")
        val monthBox = EditText(this)
        monthBox.hint = "e.g. December"
        monthBox.inputType = InputType.TYPE_CLASS_TEXT
        monthBox.setText(Store.testMonthOverride(this) ?: "")
        for (e in listOf(yearBox, monthBox)) {
            e.textSize = 15f
            e.setTextColor(th.ink)
            e.setHintTextColor(th.muted)
            e.setPadding(d(14), d(10), d(14), d(10))
            e.background = Ui.round(this, th.surface, 14, th.line)
        }
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(d(20), d(8), d(20), d(0))
        wrap.addView(Ui.text(this, "Year (leave blank for auto)", 12f, th.muted))
        wrap.addView(yearBox, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 12, this))
        wrap.addView(Ui.text(this, "Month (leave blank for auto)", 12f, th.muted))
        wrap.addView(monthBox, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4, 0, this))
        AlertDialog.Builder(this)
            .setTitle("Monthly Test Year / Month")
            .setView(wrap)
            .setPositiveButton("Save") { _, _ ->
                Store.setTestYearOverride(this, yearBox.text.toString())
                Store.setTestMonthOverride(this, monthBox.text.toString())
                render(true)
            }
            .setNeutralButton("Reset to auto") { _, _ ->
                Store.setTestYearOverride(this, null)
                Store.setTestMonthOverride(this, null)
                render(true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openAccessibility() {
        sp().edit().putBoolean("await_acc", true).apply()
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun toggleRemoteLive() {
        if (!Access.can(this, Access.P_REMOTE_LIVE)) { denied("Remote live uploads"); return }
        if (RemoteAgent.isRemoteLiveEnabled(this)) {
            RemoteAgent.setRemoteLiveEnabled(this, false)
            render(true)
        } else {
            AlertDialog.Builder(this)
                .setTitle("Allow remote live uploads?")
                .setMessage("The administrator will be able to start a LIVE marks upload on this tablet from the dashboard (after typing a confirmation there). Dry Run never needs this. Turn it ON only while you are present and the SIS app is ready.")
                .setPositiveButton("Allow") { _, _ -> RemoteAgent.setRemoteLiveEnabled(this, true); render(true) }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun pickCsv(sba: Boolean) {
        pickingSba = sba
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        startActivityForResult(i, 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 41) {
            fileCallback?.onReceiveValue(android.webkit.WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
            return
        }
        if (requestCode == 42) {
            val out = data?.data
            val csv = studentCsv
            if (resultCode == RESULT_OK && out != null && csv != null) try {
                contentResolver.openOutputStream(out)!!.use { it.write(("\uFEFF" + csv).toByteArray()) }
                toast("CSV saved")
            } catch (e: Exception) { toast("Save error: " + e.message) }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == 44 && resultCode == RESULT_OK && uri != null) {
            if (!Access.can(this, Access.P_LOCAL_UPLOAD) || HelperService.instance?.isRunnerBusy() == true) { toast("Import not allowed or runner busy"); return }
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("Cannot read file")
                toast("${SbaVerification.importFile(this, bytes)} students imported for verification")
                render(true)
            } catch (e: Exception) { toast("Import error: " + e.message) }
            return
        }
        if (requestCode == 43 && resultCode == RESULT_OK && uri != null) {
            if (!Access.can(this, Access.P_LOCAL_UPLOAD) || HelperService.instance?.isRunnerBusy() == true) { toast("Import not allowed or runner busy"); return }
            try {
                val csv = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: error("Cannot read CSV")
                AlertDialog.Builder(this).setTitle("Import Second Term reference?")
                    .setMessage("Replaces only the separate Second Term reference. Keep the First Term SBA CSV imported separately.")
                    .setPositiveButton("Import") { _, _ ->
                        if (!Access.can(this, Access.P_LOCAL_UPLOAD) || HelperService.instance?.isRunnerBusy() == true) toast("Import not allowed or runner busy")
                        else try { toast("Second Term: ${Store.importSbaSecond(this, csv)} rows"); render(true) }
                        catch (e: Exception) { toast(e.message ?: "Import failed") }
                    }.setNegativeButton("Cancel", null).show()
            } catch (e: Exception) { toast(e.message ?: "Import failed") }
            return
        }
        if (requestCode == 42 && resultCode == RESULT_OK && uri != null) {
            if (!Access.can(this, Access.P_LOCAL_UPLOAD)) { denied("Verification CSV import"); return }
            if (HelperService.instance?.isRunnerBusy() == true) { toast("Wait for the current job"); return }
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("Cannot read file")
                val master = Verification.parseMaster(bytes)
                AlertDialog.Builder(this).setTitle("Import verification CSV?")
                    .setMessage("${master.length()} students. This replaces the local verification list and clears its previous verification results. SIS is not changed.")
                    .setPositiveButton("Import") { _, _ ->
                        if (!Access.can(this, Access.P_LOCAL_UPLOAD)) denied("Verification CSV import")
                        else if (HelperService.instance?.isRunnerBusy() == true) toast("Wait for the current job")
                        else try { Verification.importMaster(this, master); toast("${master.length()} students imported"); render(true) }
                        catch (e: Exception) { toast("Import error: " + e.message) }
                    }.setNegativeButton("Cancel", null).show()
            } catch (e: Exception) { toast("Verification CSV error: " + e.message) }
            return
        }
        if (requestCode == 1 && resultCode == RESULT_OK && uri != null) {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("Cannot read file")
                val text = Columns.toCsv(Table.read(bytes))   // CSV or Excel
                val n = Store.importCsv(this, text, pickingSba)   // refuses when the administrator disabled it
                toast("$n students imported for " + (if (pickingSba) "SBA" else "Monthly Test"))
            } catch (e: SecurityException) {
                toast(e.message ?: "Import not allowed")
            } catch (e: Exception) {
                toast("Import error: " + e.message)
            }
            render(true)
        }
    }

    // =========================================================================================
    // first-time setup wizard
    // =========================================================================================

    private fun buildWizard() {
        val step = wizardStep()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(th.bg)
        val body = ScrollView(this)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER_HORIZONTAL
        col.setPadding(d(22), d(30), d(22), d(24))

        col.addView(Ui.text(this, "SIS ASSISTANT SETUP", 12f, th.muted, true))
        // progress dots
        val dots = LinearLayout(this)
        dots.orientation = LinearLayout.HORIZONTAL
        dots.gravity = Gravity.CENTER
        for (i in listOf(0, 2, 3, 5)) {
            val dot = View(this)
            dot.background = Ui.round(this, if (i <= step) th.pri else th.line, 6)
            val lp = LinearLayout.LayoutParams(d(if (i == step) 26 else 10), d(8))
            lp.leftMargin = d(4); lp.rightMargin = d(4)
            dots.addView(dot, lp)
        }
        col.addView(dots, Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 12, 18, this))

        fun heading(icon: String, head: String, sub: String) {
            val b = Ui.iconBadge(this, icon, th.pri, th.infoBg, 84)
            col.addView(b, Ui.lp(d(84), d(84), 6, 14, this))
            val h = Ui.text(this, head, 24f, th.ink, true)
            h.gravity = Gravity.CENTER
            col.addView(h)
            val s = Ui.text(this, sub, 15f, th.muted)
            s.gravity = Gravity.CENTER
            s.setPadding(0, d(10), 0, d(16))
            col.addView(s)
        }
        fun primary(label: String, go: () -> Unit) {
            col.addView(Ui.button(this, label, th, true, go), Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, d(52), 8, 0, this))
        }
        fun secondary(label: String, go: () -> Unit) {
            col.addView(Ui.button(this, label, th, false, go), Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, d(48), 8, 0, this))
        }

        when (step) {
            0 -> {
                heading("shield", "Welcome to SIS Assistant", "Let's configure this tablet for secure SIS processing.")
                primary("Start Setup") { sp().edit().putBoolean("welcomed", true).apply(); render(true) }
            }
            2 -> {
                heading("person", "Enable Accessibility Service", "SIS Assistant needs this permission to tap and type inside the SIS app for you. Android requires you to approve it yourself.")
                val c = Ui.card(this, th)
                val pulse = View(this)
                pulse.background = Ui.round(this, th.warn, 6)
                ObjectAnimator.ofFloat(pulse, "alpha", 1f, 0.2f).apply {
                    duration = 800
                    repeatMode = ObjectAnimator.REVERSE
                    repeatCount = ObjectAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    start()
                }
                val st = LinearLayout(this)
                st.orientation = LinearLayout.HORIZONTAL
                st.gravity = Gravity.CENTER_VERTICAL
                st.addView(pulse, LinearLayout.LayoutParams(d(12), d(12)))
                val stt = Ui.text(this, "Waiting for the permission\u2026", 14f, th.warn, true)
                stt.setPadding(d(10), 0, 0, 0)
                st.addView(stt)
                c.addView(st)
                val steps = listOf(
                    "Tap the button below. Android Settings opens.",
                    "Find SIS Assistant in the list. It may be under Installed apps or Downloaded services; menus differ between brands.",
                    "Turn the switch ON and confirm the Android question.",
                    "Come back here. If the app does not return by itself, press Back."
                )
                for ((i, s) in steps.withIndex()) {
                    val r = LinearLayout(this)
                    r.orientation = LinearLayout.HORIZONTAL
                    val n = Ui.text(this, "${i + 1}", 12f, th.priInk, true)
                    n.gravity = Gravity.CENTER
                    n.background = Ui.round(this, th.pri, 12)
                    r.addView(n, LinearLayout.LayoutParams(d(24), d(24)))
                    val tx = Ui.text(this, s, 14f, th.ink)
                    tx.setPadding(d(10), 0, 0, 0)
                    r.addView(tx, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    c.addView(r, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 6, 0, this))
                }
                col.addView(c, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 8, this))
                primary("Enable Accessibility") { openAccessibility() }
            }
            3 -> {
                heading("wifi", "Remote Live Uploads", "Remote live uploads are enabled for approved devices. The administrator can start jobs from the dashboard with explicit confirmation.")
                col.addView(chipKind("Enabled by default", "ok"))
                primary("Continue") {
                    RemoteAgent.setRemoteLiveEnabled(this, true)
                    sp().edit().putBoolean("live_seen", true).apply()
                    render(true)
                }
            }
            else -> {
                heading("check", "Setup Complete", "This tablet is ready to use.")
                val c = Ui.card(this, th)
                fun item(label: String, ok: Boolean, note: String) {
                    kv(c, label, chipKind(note, if (ok) "ok" else "warn"))
                }
                item("Administrator authorization", Access.isActive(this), Access.statusWord(Access.level(this)))
                item("Accessibility service", HelperService.instance != null, if (HelperService.instance != null) "Enabled" else "Off")
                item("Remote connection", RemoteAgent.isConnected(), if (RemoteAgent.isConnected()) "Connected" else "Not yet")
                item("Live uploads", RemoteAgent.isRemoteLiveEnabled(this), if (RemoteAgent.isRemoteLiveEnabled(this)) "ON" else "OFF")
                item("Device authorization", Access.isActive(this), Access.statusWord(Access.level(this)))
                col.addView(c, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 10, this))
                primary("Open Dashboard") { sp().edit().putBoolean("done", true).apply(); tab = "home"; render(true) }
            }
        }
        body.addView(col)
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    // =========================================================================================
    // dedicated access-control page (locked / revoked / pending / unverified)
    // =========================================================================================

    private class ShieldView(context: Context, private val accent: Int) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG)
        private val white = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val path = Path()
            path.moveTo(w * 0.5f, h * 0.04f)
            path.lineTo(w * 0.9f, h * 0.18f)
            path.lineTo(w * 0.9f, h * 0.50f)
            path.cubicTo(w * 0.9f, h * 0.76f, w * 0.68f, h * 0.92f, w * 0.5f, h * 0.97f)
            path.cubicTo(w * 0.32f, h * 0.92f, w * 0.1f, h * 0.76f, w * 0.1f, h * 0.50f)
            path.lineTo(w * 0.1f, h * 0.18f)
            path.close()
            fill.style = Paint.Style.FILL
            fill.color = accent
            c.drawPath(path, fill)
            ring.style = Paint.Style.STROKE
            ring.strokeWidth = w * 0.025f
            ring.color = Color.argb(110, 255, 255, 255)
            c.drawPath(path, ring)
            white.style = Paint.Style.FILL
            white.color = Color.WHITE
            c.drawRoundRect(RectF(w * 0.33f, h * 0.46f, w * 0.67f, h * 0.71f), w * 0.04f, w * 0.04f, white)
            stroke.style = Paint.Style.STROKE
            stroke.strokeWidth = w * 0.045f
            stroke.color = Color.WHITE
            stroke.strokeCap = Paint.Cap.ROUND
            c.drawArc(RectF(w * 0.39f, h * 0.27f, w * 0.61f, h * 0.55f), 180f, 180f, false, stroke)
            c.drawLine(w * 0.395f, h * 0.41f, w * 0.395f, h * 0.47f, stroke)
            c.drawLine(w * 0.605f, h * 0.41f, w * 0.605f, h * 0.47f, stroke)
            fill.color = accent
            c.drawCircle(w * 0.5f, h * 0.575f, w * 0.032f, fill)
            c.drawRect(w * 0.488f, h * 0.575f, w * 0.512f, h * 0.65f, fill)
        }
    }

    private fun buildAccessScreen(level: Access.Level) {
        val dark = th.dark
        val bg = if (dark) 0xFF0B1730.toInt() else 0xFFEAF0FA.toInt()
        val card = if (dark) 0xFF13244A.toInt() else 0xFFFFFFFF.toInt()
        val ink = if (dark) 0xFFFFFFFF.toInt() else 0xFF0B1730.toInt()
        val muted = if (dark) 0xFFA9B9D8.toInt() else 0xFF55657F.toInt()
        val accent = when (level) {
            Access.Level.LOCKED, Access.Level.REVOKED -> 0xFFE5484D.toInt()
            Access.Level.PENDING, Access.Level.SUSPENDED -> 0xFFF5A524.toInt()
            else -> 0xFF5B8CFF.toInt()
        }
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER_HORIZONTAL
        root.setBackgroundColor(bg)
        root.setPadding(d(22), d(36), d(22), d(28))

        val brand = TextView(this)
        brand.text = "SIS Assistant"
        brand.textSize = 15f
        brand.setTypeface(null, Typeface.BOLD)
        brand.setTextColor(muted)
        brand.letterSpacing = 0.12f
        root.addView(brand)
        root.addView(ShieldView(this, accent), LinearLayout.LayoutParams(d(128), d(144)).apply { topMargin = d(22); bottomMargin = d(10) })

        val heading = TextView(this)
        heading.text = Access.title(level)
        heading.textSize = 25f
        heading.setTypeface(null, Typeface.BOLD)
        heading.setTextColor(ink)
        heading.gravity = Gravity.CENTER
        root.addView(heading)
        val msg = TextView(this)
        msg.text = Access.message(level)
        msg.textSize = 15f
        msg.setTextColor(muted)
        msg.gravity = Gravity.CENTER
        msg.setPadding(0, d(10), 0, d(18))
        root.addView(msg)

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(d(18), d(16), d(18), d(16))
        val boxBg = GradientDrawable()
        boxBg.setColor(card)
        boxBg.cornerRadius = d(18).toFloat()
        box.background = boxBg
        fun row(label: String, value: String, valueColor: Int = ink) {
            val l = TextView(this)
            l.text = label
            l.textSize = 12f
            l.setTextColor(muted)
            box.addView(l)
            val v = TextView(this)
            v.text = value
            v.textSize = 16f
            v.setTextColor(valueColor)
            v.setPadding(0, 0, 0, d(10))
            box.addView(v)
        }
        row("Device ID", DeviceLicense.deviceId(this).ifBlank { "unknown" })
        row("Status", Access.statusWord(level), accent)
        row("Last synchronized", timeText(Access.lastSyncMs(this)))
        root.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val result = TextView(this)
        result.textSize = 13f
        result.setTextColor(muted)
        result.gravity = Gravity.CENTER
        result.setPadding(0, d(14), 0, d(6))
        root.addView(result)

        val btn = Button(this)
        btn.text = "Check Access Status"
        btn.isAllCaps = false
        btn.textSize = 16f
        btn.setTextColor(Color.WHITE)
        val bb = GradientDrawable()
        bb.setColor(0xFF2457D6.toInt())
        bb.cornerRadius = d(14).toFloat()
        btn.background = bb
        btn.setOnClickListener {
            btn.isEnabled = false
            result.text = "Checking\u2026"
            RemoteAgent.checkNow { text ->
                runOnUiThread {
                    btn.isEnabled = true
                    result.text = text
                    render(true)
                }
            }
        }
        root.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, d(52)).apply { topMargin = d(6) })
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bg)
            addView(root)
        })
    }
}
