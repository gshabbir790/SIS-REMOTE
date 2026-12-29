package com.gshabbir.sisassistant

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Date
import kotlin.math.abs

class HelperService : AccessibilityService() {
    companion object { var instance: HelperService? = null }

    @Volatile var lastToast: String = ""
    @Volatile var lastToastAt: Long = 0L
    @Volatile private var noteText: String = ""

    private val h = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var runner: Runner? = null

    // One overlay window. Its three states only show/hide views inside it (no window add/remove).
    private var panel: DragPanel? = null
    private var curtain: TextView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var fullBox: LinearLayout? = null
    private var miniBtn: TextView? = null
    private var panelBg: GradientDrawable? = null
    private var statusView: TextView? = null
    private var noteView: TextView? = null
    private var state = 0          // 0 = full panel, 1 = small "SIS" button on the screen edge, 2 = hidden
    private var dockLeft = false

    // What the user selected on the panel
    private var tab = 0            // 0 = none yet, 1 = Monthly Test, 2 = SBA
    private var term = 0           // SBA only: 1 = 1st Term, 2 = 2nd Term, 3 = Final Term (0 = not chosen)
    private var overwrite = false  // SBA only
    private var armedKey = ""      // SBA live runs need a second tap to confirm
    private var armedAt = 0L

    private var tabMonthly: TextView? = null
    private var tabSba: TextView? = null
    private var termRow: LinearLayout? = null
    private val termChips = arrayOfNulls<TextView>(3)
    private var actionBox: LinearLayout? = null
    private var overwriteChip: TextView? = null
    private var dualBox: LinearLayout? = null
    private var dualStatus: TextView? = null

    // Progress-only view used while the tablet is remotely managed
    private var tabsBox: LinearLayout? = null
    private var remoteBox: LinearLayout? = null
    private var remoteLine1: TextView? = null
    private var remoteLine2: TextView? = null
    private var barFill: View? = null
    private var barRest: View? = null
    private var remoteStopChip: TextView? = null
    private var remoteShown = false
    private var forcedHidden = false
    private val accessListener: () -> Unit = { h.post { updateStatus() } }

    private val tick = object : Runnable {
        override fun run() { updateStatus(); h.postDelayed(this, 1000) }
    }

    override fun onServiceConnected() {
        instance = this
        runner = Runner(this)
        Store.scope = ""
        buildPanel()
        note("Select Monthly Test or SBA")
        h.post(tick)
        Access.addListener(accessListener)
        // Setup wizard: the person just enabled Accessibility. Bring the app back to the front where Android allows it.
        try {
            val sp = getSharedPreferences("setup", Context.MODE_PRIVATE)
            if (sp.getBoolean("await_acc", false)) {
                sp.edit().putBoolean("await_acc", false).apply()
                val back = Intent(this, MainActivity::class.java)
                back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                startActivity(back)
            }
        } catch (_: Exception) { }
        // Remote management: (re)start the agent and tell it the Accessibility service is available.
        RemoteAgent.start(applicationContext)
        RemoteAgent.onAccessibilityChanged(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null && event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val cls = event.className?.toString() ?: ""
            if (cls.contains("Toast")) {
                lastToast = event.text.joinToString(" ")
                lastToastAt = System.currentTimeMillis()
            }
        }
    }

    override fun onInterrupt() { }

    override fun onUnbind(intent: Intent?): Boolean {
        runner?.stop("accessibility_off")
        hideCurtain()
        Access.removeListener(accessListener)
        RemoteAgent.onAccessibilityChanged(false)
        h.removeCallbacks(tick)
        panel?.let { try { wm?.removeView(it) } catch (_: Exception) { } }
        panel = null
        instance = null
        return super.onUnbind(intent)
    }

    fun note(msg: String) { noteText = msg }

    // ---------------- remote management hooks (called by RemoteAgent on the main thread) ----------------
    /** Local-only, read-only verification; shares the runner lock with entry jobs. */
    /** Start from the app's Action tab; the app has already asked for confirmation. */
    fun appRun(panelTab: Int, sbaTerm: Int, dry: Boolean, limit: Int, onlyFailed: Boolean, overwriteOn: Boolean): String? {
        if (runner == null) return "Accessibility service not ready"
        if (isRunnerBusy()) return "Stop the current run first"
        selectTab(panelTab)
        if (panelTab == 2) selectTerm(sbaTerm)
        overwrite = overwriteOn
        refreshUi()
        if (!requireReady()) return noteText.ifBlank { "Not ready" }
        return runner?.start(dry, limit, onlyFailed, tab, term, overwrite)
    }

    fun startSbaVerification(limit: Int): String? =
        runner?.let { it.startSbaVerification(limit) } ?: if (runner == null) "Accessibility service not ready" else null

    fun startVerification(limit: Int): String? = runner?.startVerification(limit) ?: if (runner == null) "Accessibility service not ready" else null

    fun isRunnerBusy(): Boolean = runner?.running == true
    fun panelTab(): Int = tab
    fun panelTerm(): Int = term

    /** Cooperative stop; the Runner checks its flag between steps and inside every wait. */
    fun requestStop(reason: String = "remote_stop") {
        runner?.stop(reason)
        note("Stop requested remotely")
    }

    fun isRunnerPaused(): Boolean = runner?.paused == true

    /** Snapshot for the tablet's Live Progress screen (running or last finished job). */
    fun liveState(): LiveState? = runner?.live

    fun requestPause() {
        runner?.requestPause()
        note("Pause requested: the current student will finish first")
    }

    fun requestResume() {
        runner?.resumeRun()
        note("Resuming")
    }

    /** True when the screen is off or the keyguard is showing: Android then hides other apps from automation. */
    fun isScreenLockedOrOff(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val screenOff = !pm.isInteractive
            val locked = km.isKeyguardLocked
            screenOff || locked
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Starts the existing automation engine for a validated remote command. Returns null when the
     * run started, otherwise the reason it did not. Must be called on the main thread because it
     * updates the floating panel exactly as a local selection would.
     */
    fun remoteStart(
        dry: Boolean, limit: Int, onlyFailed: Boolean, tabN: Int, termN: Int, overwriteOn: Boolean, listener: RunListener
    ): String? {
        val r = runner ?: return "Automation engine is not ready"
        if (r.running) return "Another job is already running"
        tab = tabN
        term = if (tabN == 2) termN else 0
        overwrite = overwriteOn
        armedKey = ""
        Store.scope = scopeFor()
        refreshUi()
        note("Remote command: " + (if (dry) "DRY RUN" else "START") + " - " + Store.scopeLabel())
        return r.startRemote(dry, limit, onlyFailed, tabN, termN, overwriteOn, listener)
    }

    /** Used by the app's "Show panel" button. */
    fun reopenPanel() {
        if (!Access.can(this, Access.P_FLOAT)) return   // the administrator controls the floating panel
        h.post { state = 0; applyState() }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------------- views ----------------
    private fun chip(label: String, color: Int, action: () -> Unit): TextView {
        val t = TextView(this)
        t.text = label
        t.textSize = 10.5f
        t.setTextColor(0xFFFFFFFF.toInt())
        t.typeface = Typeface.DEFAULT_BOLD
        t.gravity = Gravity.CENTER
        t.setPadding(dp(4), dp(5), dp(4), dp(5))
        val bg = GradientDrawable()
        bg.setColor(color)
        bg.cornerRadius = dp(10).toFloat()
        t.background = bg
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.rightMargin = dp(4)
        t.layoutParams = params
        t.setOnClickListener { action() }
        return t
    }

    private fun setChipColor(t: TextView?, color: Int) {
        val bg = t?.background as? GradientDrawable ?: return
        bg.setColor(color)
    }

    /** Distribute controls evenly across the available full screen width. */
    private fun addWeightedChip(parent: LinearLayout, child: View, weight: Float = 1f) {
        parent.addView(
            child,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
                rightMargin = dp(3)
            }
        )
    }

    /** A full-screen, non-touchable cover shown while Runner is reading or typing student
     *  data, so Form-B numbers, names and marks are not visible on the tablet's screen.
     *  The floating panel is re-added above it so progress and Stop stay usable. */
    fun showCurtain(msg: String) {
        if (curtain != null) { curtain?.text = msg; return }
        try {
            val v = TextView(this)
            v.setBackgroundColor(0xFF10131A.toInt())
            v.setTextColor(0xFF8793AD.toInt())
            v.textSize = 13f
            v.gravity = Gravity.CENTER
            v.text = msg
            val cp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT)
            wm?.addView(v, cp)
            curtain = v
            // Re-add the panel so it stacks above the curtain, not under it.
            panel?.let { pv -> try { wm?.removeView(pv) } catch (_: Exception) { }; try { wm?.addView(pv, lp) } catch (_: Exception) { } }
        } catch (_: Exception) { }
    }

    fun hideCurtain() {
        curtain?.let { try { wm?.removeView(it) } catch (_: Exception) { } }
        curtain = null
    }

    private fun buildPanel() {
        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        wm = manager

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = 0
        params.y = dp(140)
        lp = params

        val p = DragPanel(this, { dx, dy -> moveBy(dx, dy) }, { snapIfMini() })
        p.orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable()
        bg.setColor(0xF01B2433.toInt())
        bg.cornerRadius = dp(16).toFloat()
        bg.setStroke(dp(1), 0xFF3B4A66.toInt())
        panelBg = bg

        val full = LinearLayout(this)
        full.orientation = LinearLayout.VERTICAL

        // ---- header: title/progress, minimize, close ----
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        val status = TextView(this)
        status.setTextColor(0xFFFFFFFF.toInt())
        status.textSize = 13f
        status.maxLines = 2
        status.typeface = Typeface.DEFAULT_BOLD
        status.text = "SIS Assistant"
        statusView = status
        val slp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        slp.rightMargin = dp(8)
        header.addView(status, slp)
        header.addView(debugChip(chip("Dump", 0xFF5A6B8C.toInt()) { dump(0) }))
        header.addView(debugChip(chip("Log", 0xFF5A6B8C.toInt()) { saveFile(Store.readLog(this), "sis_log_", ".txt") }))
        for (b in listOf(chip("\u2013", 0xFF4A5568.toInt()) { minimize() }, chip("\u2715", 0xFF8A3030.toInt()) { closeAll() })) {
            b.textSize = 18f
            b.setPadding(0, 0, 0, 0)
            val big = LinearLayout.LayoutParams(dp(42), dp(42))
            big.leftMargin = dp(4)
            header.addView(b, big)
        }

        val noteTv = TextView(this)
        noteTv.setTextColor(0xFFB8C4D9.toInt())
        noteTv.textSize = 11f
        noteTv.maxLines = 1
        noteTv.ellipsize = android.text.TextUtils.TruncateAt.END
        noteTv.setPadding(0, dp(2), dp(6), dp(6))
        noteTv.visibility = View.GONE
        noteView = noteTv

        // ---- main tabs ----
        val tabs = LinearLayout(this)
        tabs.orientation = LinearLayout.HORIZONTAL
        tabs.setPadding(0, dp(2), 0, dp(4))
        val tm = chip("Monthly Test", 0xFF3B4A66.toInt()) { selectTab(1) }
        val ts = chip("SBA", 0xFF3B4A66.toInt()) { selectTab(2) }
        tabMonthly = tm
        tabSba = ts
        addWeightedChip(tabs, tm, 1.2f)
        addWeightedChip(tabs, ts, 0.8f)
        tabsBox = tabs

        // ---- SBA term selector (only visible on the SBA tab) ----
        val tr = LinearLayout(this)
        tr.orientation = LinearLayout.HORIZONTAL
        tr.setPadding(0, 0, 0, dp(4))
        val names = arrayOf("1st Term", "2nd Term", "Final Term")
        for (i in 0 until 3) {
            val c = chip(names[i], 0xFF3B4A66.toInt()) { selectTerm(i + 1) }
            termChips[i] = c
            addWeightedChip(tr, c)
        }
        tr.visibility = View.GONE
        termRow = tr

        // ---- actions (visible after a tab is selected) ----
        val actions = LinearLayout(this)
        actions.orientation = LinearLayout.VERTICAL
        val row1 = LinearLayout(this)
        row1.orientation = LinearLayout.HORIZONTAL
        addWeightedChip(row1, chip("Dry", 0xFFE58E26.toInt()) { doDry() })
        addWeightedChip(row1, chip("\u25B6 5", 0xFF2D7DD2.toInt()) { doRun(5, false, "first 5") })
        addWeightedChip(row1, chip("\u25B6 All", 0xFF2E9E5B.toInt()) { doRun(0, false, "all students") })
        addWeightedChip(row1, chip("\u25A0 Stop", 0xFFD64545.toInt()) { runner?.stop("local_stop"); note("Stop requested") })
        addWeightedChip(row1, debugChip(chip("Dump", 0xFF5A6B8C.toInt()) { dump(0) }))
        addWeightedChip(row1, debugChip(chip("Log", 0xFF5A6B8C.toInt()) { saveFile(Store.readLog(this), "sis_log_", ".txt") }))
        val row2 = LinearLayout(this)
        row2.orientation = LinearLayout.HORIZONTAL
        row2.setPadding(0, dp(5), 0, 0)
        addWeightedChip(row2, chip("\u21BB Rerun Failed", 0xFF7A4FD0.toInt()) { doRun(0, true, "failed students") }, 1.25f)
        val reportChip = chip("Report", 0xFF0F8B8D.toInt()) {
            saveFile(Report.build(this), "sis_report_" + scopeTag() + "_", ".csv")
        }
        addWeightedChip(row2, reportChip, 0.8f)
        val ow = chip("Overwrite: OFF", 0xFF3B4A66.toInt()) {
            if (runner?.running == true) { note("Stop the current run first") }
            else { overwrite = !overwrite; armedKey = ""; refreshUi() }
        }
        overwriteChip = ow
        ow.visibility = View.GONE
        addWeightedChip(row2, ow, 1.1f)
        actions.addView(row1)
        val dual = LinearLayout(this)
        dual.orientation = LinearLayout.VERTICAL
        val ds = TextView(this)
        ds.setTextColor(0xFFFFFFFF.toInt())
        ds.textSize = 12f
        dualStatus = ds
        dual.addView(ds)
        val dr = LinearLayout(this)
        dr.orientation = LinearLayout.HORIZONTAL
        addWeightedChip(dr, chip("Dual: Validate", 0xFF0F8B8D.toInt()) { doDry() })
        addWeightedChip(dr, chip("Dual: Run 5", 0xFF2D7DD2.toInt()) { doRun(5, false, "dual first 5") })
        addWeightedChip(dr, chip("Dual: Run All", 0xFF2E9E5B.toInt()) { doRun(0, false, "dual all") })
        dual.addView(dr)
        dual.visibility = View.GONE
        dualBox = dual
        actions.addView(dual)
        val suggest = chip("SBA 1st: Suggest marks (read only)", 0xFF0F8B8D.toInt()) {
            if (tab != 2 || term != 1) note("Select SBA > 1st Term first")
            else {
                val error = runner?.startSbaSuggestions()
                if (error != null) note(error)
            }
        }
        val readMarks = chip("Read All Saved Marks - SBA 1st Term", 0xFF0F8B8D.toInt()) {
            if (tab != 2 || term != 1) note("Select SBA > 1st Term first")
            else {
                val error = runner?.startSbaSuggestions(readOnlyMarks = true)
                if (error != null) note(error)
            }
        }
        actions.addView(row2)
        actions.visibility = View.GONE
        actionBox = actions

        full.addView(header)
        full.addView(noteTv)
        full.addView(tabs)
        full.addView(tr)
        // ---- progress-only view (shown instead of tabs/actions while remotely managed) ----
        val rbox = LinearLayout(this)
        rbox.orientation = LinearLayout.VERTICAL
        rbox.minimumWidth = dp(230)
        rbox.visibility = View.GONE
        val r1 = TextView(this)
        r1.setTextColor(0xFFFFFFFF.toInt())
        r1.textSize = 13f
        r1.setPadding(0, dp(2), 0, dp(4))
        remoteLine1 = r1
        val track = LinearLayout(this)
        track.orientation = LinearLayout.HORIZONTAL
        track.weightSum = 100f
        val tbg = GradientDrawable()
        tbg.setColor(0xFF3B4A66.toInt())
        tbg.cornerRadius = dp(6).toFloat()
        track.background = tbg
        val fill = View(this)
        val fbg = GradientDrawable()
        fbg.setColor(0xFF2E9E5B.toInt())
        fbg.cornerRadius = dp(6).toFloat()
        fill.background = fbg
        val rest = View(this)
        track.addView(fill, LinearLayout.LayoutParams(0, dp(10), 0f))
        track.addView(rest, LinearLayout.LayoutParams(0, dp(10), 100f))
        barFill = fill
        barRest = rest
        val r2 = TextView(this)
        r2.setTextColor(0xFFB8C4D9.toInt())
        r2.textSize = 12f
        r2.setPadding(dp(10), 0, dp(4), dp(2))
        r2.gravity = Gravity.END
        remoteLine2 = r2
        val stopRow = LinearLayout(this)
        stopRow.orientation = LinearLayout.HORIZONTAL
        stopRow.setPadding(0, dp(6), 0, 0)
        val stopChip = chip("\u25A0 Stop", 0xFFD64545.toInt()) { runner?.stop("local_stop"); note("Stop requested") }
        stopChip.visibility = View.GONE
        remoteStopChip = stopChip
        val textRow = LinearLayout(this)
        textRow.orientation = LinearLayout.HORIZONTAL
        textRow.gravity = Gravity.CENTER_VERTICAL
        textRow.addView(r1, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        textRow.addView(r2)
        rbox.addView(textRow)
        val progressRow = LinearLayout(this)
        progressRow.orientation = LinearLayout.HORIZONTAL
        progressRow.gravity = Gravity.CENTER_VERTICAL
        progressRow.addView(track, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        progressRow.addView(stopChip)
        rbox.addView(progressRow)
        remoteBox = rbox

        full.addView(actions)
        full.addView(rbox)
        fullBox = full

        // ---- small round button on the screen edge ----
        val size = dp(46)
        val mini = TextView(this)
        mini.text = "SIS"
        mini.textSize = 12f
        mini.typeface = Typeface.DEFAULT_BOLD
        mini.setTextColor(0xFFFFFFFF.toInt())
        mini.gravity = Gravity.CENTER
        val mbg = GradientDrawable()
        mbg.shape = GradientDrawable.OVAL
        mbg.setColor(0xFF16A34A.toInt())
        mbg.setStroke(dp(3), 0xFFFFC107.toInt())   // golden ring
        mini.background = mbg
        mini.visibility = View.GONE
        mini.setOnClickListener { state = 0; applyState() }
        miniBtn = mini

        p.addView(full)
        p.addView(mini, LinearLayout.LayoutParams(size, size))
        panel = p
        manager.addView(p, params)
        applyState()
        refreshUi()
    }

    // ---------------- tab / term selection ----------------
    private fun scopeFor(): String = if (tab == 2) "sba$term" else ""
    private fun scopeTag(): String = if (Store.scope.isEmpty()) "monthly" else Store.scope
    private fun termName(t: Int): String = when (t) { 1 -> "1st Term"; 2 -> "2nd Term"; 3 -> "Final Term"; else -> "?" }

    private fun selectTab(t: Int) {
        if (runner?.running == true) { note("Stop the current run first"); return }
        tab = t
        term = 0
        overwrite = false
        armedKey = ""
        Store.scope = scopeFor()
        note(if (t == 2) "Select the term you want to upload" else "")
        refreshUi()
    }

    private fun selectTerm(t: Int) {
        if (runner?.running == true) { note("Stop the current run first"); return }
        term = t
        overwrite = false
        armedKey = ""
        Store.scope = scopeFor()
        note(if (t == 1) "SBA Dual Term: First + Second Term" else "SBA - ${termName(t)}")
        refreshUi()
    }

    private val debugChips = ArrayList<View>()
    private fun debugChip(v: TextView): TextView { debugChips.add(v); return v }

    private fun refreshUi() {
        debugChips.forEach { it.visibility = if (remoteMode()) View.GONE else View.VISIBLE }
        val on = 0xFF2563EB.toInt()
        val off = 0xFF3B4A66.toInt()
        setChipColor(tabMonthly, if (tab == 1) on else off)
        setChipColor(tabSba, if (tab == 2) on else off)
        termRow?.visibility = if (tab == 2) View.VISIBLE else View.GONE
        for (i in 0 until 3) {
            val chip = termChips[i]
            // Once selected, hide the other terms to keep the panel compact.
            chip?.visibility = if (term == 0 || term == i + 1) View.VISIBLE else View.GONE
            setChipColor(chip, if (term == i + 1) 0xFFB5651D.toInt() else off)
        }
        dualBox?.visibility = if (tab == 2 && term == 1) View.VISIBLE else View.GONE
        if (tab == 2 && term == 1) {
            val first = Store.load(this, "sba1").size
            val second = Store.secondTerm(this).size
            dualStatus?.text = "Dual Term | Term 1: $first | Term 2 unique IDs: $second"
        }
        actionBox?.visibility = if (tab != 0) View.VISIBLE else View.GONE
        overwriteChip?.visibility = if (tab == 2) View.VISIBLE else View.GONE
        overwriteChip?.text = if (overwrite) "Overwrite: ON" else "Overwrite: OFF"
        setChipColor(overwriteChip, if (overwrite) 0xFFC0392B.toInt() else off)
        updateStatus()
        val p = panel
        val m = wm
        val params = lp
        if (p != null && m != null && params != null && state == 0) {
            p.post { try { m.updateViewLayout(p, params) } catch (_: Exception) { } }
        }
    }

    private fun requireReady(): Boolean {
        if (tab == 0) { note("Select Monthly Test or SBA first"); return false }
        if (tab == 2 && term == 0) { note("Select a term first (1st / 2nd / Final)"); return false }
        return true
    }

    private fun doDry() {
        if (!requireReady()) return
        val error = runner?.start(true, 0, false, tab, term, overwrite)
        if (error != null) note(error)
    }

    private fun doRun(limit: Int, onlyFailed: Boolean, label: String) {
        if (!requireReady()) return
        if (tab == 2) {
            // Safety: a live SBA run needs a second tap, so a wrong term cannot be uploaded by accident.
            val key = "$label|$term|$overwrite"
            val now = System.currentTimeMillis()
            if (armedKey != key || now - armedAt > 6000) {
                armedKey = key
                armedAt = now
                note("CONFIRM: tap the same button again within 6 s to upload SBA - ${termName(term)} ($label)")
                return
            }
            armedKey = ""
        }
        val error = runner?.start(false, limit, onlyFailed, tab, term, overwrite)
        if (error != null) note(error)
    }

    // ---------------- states ----------------
    private fun applyState() {
        val p = panel ?: return
        val params = lp ?: return
        val m = wm ?: return
        val full = fullBox ?: return
        val mini = miniBtn ?: return
        if (state == 0) {
            p.visibility = View.VISIBLE
            full.visibility = View.VISIBLE
            mini.visibility = View.GONE
            p.background = panelBg
            p.setPadding(dp(8), dp(8), dp(4), dp(8))
        } else if (state == 1) {
            p.visibility = View.VISIBLE
            full.visibility = View.GONE
            mini.visibility = View.VISIBLE
            (mini.layoutParams as? LinearLayout.LayoutParams)?.gravity = Gravity.END
            p.background = null
            p.setPadding(0, 0, 0, 0)
        } else {
            p.visibility = View.GONE
        }
        params.width = if (state == 1) WindowManager.LayoutParams.WRAP_CONTENT else WindowManager.LayoutParams.MATCH_PARENT
        params.gravity = Gravity.TOP or Gravity.START
        // The small button stays wherever it was last dropped (first time: right edge).
        params.x = if (state != 1) 0 else if (miniX >= 0) miniX else resources.displayMetrics.widthPixels - dp(46)
        try { m.updateViewLayout(p, params) } catch (_: Exception) { }
        // fix the position once the new size is known
        p.post {
            val dm = resources.displayMetrics
            if (state == 1) {
                params.x = params.x.coerceIn(0, maxOf(0, dm.widthPixels - p.width))
            } else if (state == 0) {
                params.x = 0
                params.y = params.y.coerceIn(0, maxOf(0, dm.heightPixels - p.height))
            }
            try { m.updateViewLayout(p, params) } catch (_: Exception) { }
        }
        updateStatus()
    }

    private fun minimize() {
        val p = panel ?: return
        val params = lp ?: return
        val dm = resources.displayMetrics
        dockLeft = false
        state = 1
        applyState()
    }

    private var closeArmedAt = 0L
    private var miniX = -1

    /**
     * Close (x): needs a second tap within 5 seconds, then stops any running job (a person's stop,
     * not a failure), hides the panel and turns this Accessibility service OFF. Android never lets an
     * app switch Accessibility on by itself, so it must be re-enabled manually in Settings.
     */
    private fun closeAll() {
        val now = System.currentTimeMillis()
        if (now - closeArmedAt > 5000) {
            closeArmedAt = now
            note("Tap \u2715 again within 5 seconds to close the panel and turn OFF the Accessibility service")
            return
        }
        closeArmedAt = 0L
        runner?.stop("local_stop")
        state = 2
        applyState()
        toast("Accessibility is turning OFF. To use SIS Assistant again, turn it on in Settings > Accessibility")
        h.postDelayed({ try { disableSelf() } catch (_: Exception) { } }, 700)
    }

    private fun moveBy(dx: Int, dy: Int) {
        val p = panel ?: return
        val params = lp ?: return
        val m = wm ?: return
        val dm = resources.displayMetrics
        params.x = if (state == 1) (params.x + dx).coerceIn(0, maxOf(0, dm.widthPixels - p.width)) else 0
        if (state == 1) miniX = params.x
        params.y = (params.y + dy).coerceIn(0, maxOf(0, dm.heightPixels - p.height))
        try { m.updateViewLayout(p, params) } catch (_: Exception) { }
        if (state == 1) showCloseTarget()
    }

    private var closeTarget: android.widget.TextView? = null

    private fun inCloseZone(): Boolean {
        val p = panel ?: return false
        val y = lp?.y ?: return false
        return y + p.height >= resources.displayMetrics.heightPixels - dp(150)
    }

    private fun showCloseTarget() {
        val m = wm ?: return
        if (closeTarget == null) {
            val t = android.widget.TextView(this)
            t.text = "\u2715 Close"
            t.textSize = 18f
            t.setTextColor(0xFFFFFFFF.toInt())
            t.setPadding(dp(24), dp(14), dp(24), dp(14))
            val at = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT)
            at.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            at.y = dp(40)
            try { m.addView(t, at); closeTarget = t } catch (_: Exception) { return }
        }
        closeTarget?.setBackgroundColor(if (inCloseZone()) 0xFFDC2626.toInt() else 0xCC334155.toInt())
    }

    private fun hideCloseTarget() {
        closeTarget?.let { try { wm?.removeView(it) } catch (_: Exception) { } }
        closeTarget = null
    }

    /** When the small button is released it sticks to the nearest screen edge. */
    private fun snapIfMini() {
        if (state != 1) return
        hideCloseTarget()
        if (inCloseZone()) {
            // Dropping on the target is deliberate, so no second confirmation.
            closeArmedAt = System.currentTimeMillis()
            closeAll()
            return
        }
        val p = panel ?: return
        val params = lp ?: return
        val m = wm ?: return
        val dm = resources.displayMetrics
        dockLeft = false
        try { m.updateViewLayout(p, params) } catch (_: Exception) { }
    }

    // ---------------- status ----------------
    /** Progress-only view unless the administrator granted local control for this tablet. */
    private fun remoteMode(): Boolean = !Access.can(this, Access.P_LOCAL_PANEL)

    private fun setBar(pct: Int) {
        val f = barFill?.layoutParams as? LinearLayout.LayoutParams ?: return
        val r = barRest?.layoutParams as? LinearLayout.LayoutParams ?: return
        val v = pct.coerceIn(0, 100)
        if (f.weight.toInt() == v) return
        f.weight = v.toFloat()
        r.weight = (100 - v).toFloat()
        barFill?.layoutParams = f
        barRest?.layoutParams = r
    }

    private fun updateRemoteBox() {
        val busy = runner?.running == true
        val job = runner?.live
        fun clock(ms: Long) = String.format(java.util.Locale.US, "%d:%02d", ms / 60000, ms / 1000 % 60)
        if (job != null) {
            val pct = if (job.total > 0) job.processed * 100 / job.total else 0
            val elapsed = (if (busy) System.currentTimeMillis() else job.updatedAt) - job.startedAt
            val left = if (busy && job.processed > 0) clock(elapsed / job.processed * (job.total - job.processed)) else "--"
            remoteLine1?.text = "${job.processed}/${job.total}  $pct%" + (if (job.dry) " \u00B7 DRY RUN" else "") +
                (if (job.paused) " \u00B7 PAUSED" else "")
            setBar(pct)
            remoteLine2?.text = "\u23F1 ${clock(elapsed)} \u00B7 Left $left"
        } else {
            remoteLine1?.text = "Remotely controlled \u00B7 Waiting for admin"
            setBar(0)
            remoteLine2?.text = ""
        }
        remoteStopChip?.visibility = if (busy) View.VISIBLE else View.GONE
    }

    /** Remote: the panel only shows progress; all commands are in the app's Action tab.
     *  Local: restore the tabs/term/action controls that refreshUi() last set up. */
    private fun applyMode(remote: Boolean) {
        if (remote) {
            tabsBox?.visibility = View.GONE
            termRow?.visibility = View.GONE
            actionBox?.visibility = View.GONE
            remoteBox?.visibility = View.VISIBLE
            updateRemoteBox()
        } else {
            remoteBox?.visibility = View.GONE
            tabsBox?.visibility = View.VISIBLE
            termRow?.visibility = if (tab == 2) View.VISIBLE else View.GONE
            actionBox?.visibility = if (tab != 0) View.VISIBLE else View.GONE
        }
    }

    private fun updateStatus() {
        if (!Access.can(this, Access.P_FLOAT)) {
            // Locked, revoked, unverified, or not permitted: the floating panel is not shown at all.
            if (!forcedHidden) {
                forcedHidden = true
                panel?.visibility = View.GONE
            }
            return
        }
        if (forcedHidden) {
            forcedHidden = false
            applyState()
            return
        }
        val remote = remoteMode()
        val job = runner?.live
        val t = if (job == null) "SIS Assistant" + (if (remote) " \u00B7 Remote" else "")
            else "${job.label} \u00B7 ${job.ok} OK" + (if (job.failed > 0) "  \u2022 ${job.failed} FAIL" else "")
        statusView?.text = t
        applyMode(remote)
        val nv = noteView ?: return
        if (noteText.isNotEmpty()) {
            nv.text = noteText
            nv.visibility = View.VISIBLE
        } else {
            nv.visibility = View.GONE
        }
    }

    private fun toast(msg: String) { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    private fun saveFile(text: String, prefix: String, ext: String) {
        val name = prefix + Exporter.stamp() + ext
        if (Exporter.saveText(this, text, name)) toast("Saved: Downloads/SISHelper/$name") else toast("Could not save the file")
    }

    // ---------------- dump ----------------
    private fun dump(delayMs: Long) {
        h.postDelayed({
            try {
                val roots = windows.mapNotNull { it.root }.filter { it.packageName?.toString() != packageName }
                val list = if (roots.isNotEmpty()) roots else listOfNotNull(rootInActiveWindow)
                if (list.isEmpty()) {
                    toast("Screen not available, please try again")
                    return@postDelayed
                }
                val sb = StringBuilder()
                sb.append("time=").append(Date().toString()).append('\n')
                for (r in list) {
                    sb.append("=== window pkg=").append(r.packageName).append('\n')
                    walk(r, 0, sb)
                }
                saveFile(sb.toString(), "sis_dump_", ".txt")
            } catch (e: Exception) {
                toast("Dump error: " + e.message)
            }
        }, delayMs)
    }

    private fun walk(n: AccessibilityNodeInfo, depth: Int, sb: StringBuilder) {
        if (depth > 60) return
        val r = Rect()
        n.getBoundsInScreen(r)
        sb.append("  ".repeat(depth)).append(n.className)
            .append(" id=").append(n.viewIdResourceName)
            .append(" text='").append(n.text).append("'")
            .append(" desc='").append(n.contentDescription).append("'")
            .append(" hint='").append(n.hintText).append("'")
            .append(" bounds=").append(r.flattenToString())
            .append(" click=").append(n.isClickable)
            .append(" edit=").append(n.isEditable)
            .append(" enabled=").append(n.isEnabled)
            .append('\n')
        for (i in 0 until n.childCount) {
            val c = n.getChild(i)
            if (c != null) walk(c, depth + 1, sb)
        }
    }
}

/** Can be dragged from anywhere; the buttons inside still work as normal clicks. */
class DragPanel(
    ctx: Context,
    private val onDrag: (Int, Int) -> Unit,
    private val onRelease: (() -> Unit)? = null
) : LinearLayout(ctx) {
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var moved = false
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY
                lastX = downX; lastY = downY
                dragging = false
                moved = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) dragging = true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return dragging
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY
                lastX = downX; lastY = downY
                moved = false
            }
            MotionEvent.ACTION_MOVE -> {
                onDrag((e.rawX - lastX).toInt(), (e.rawY - lastY).toInt())
                lastX = e.rawX; lastY = e.rawY
                moved = true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (moved) onRelease?.invoke()
                moved = false
                dragging = false
            }
        }
        return true
    }
}
