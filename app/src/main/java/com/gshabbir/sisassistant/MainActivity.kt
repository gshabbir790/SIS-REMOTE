package com.gshabbir.sisassistant

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date

/**
 * Main screen. What it shows is decided by [Access], i.e. by the administrator:
 *  - not authorized (locked / revoked / pending / unverified): a dedicated full-screen access page with NO controls;
 *  - authorized: only the features the administrator granted for this tablet.
 * Every handler re-checks [Access] again, so a stale screen can never run a forbidden action.
 */
class MainActivity : Activity() {
    private var info: TextView? = null
    private var pickingSba = false
    private var lastKey = ""
    private val accessListener: () -> Unit = { runOnUiThread { render(false) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RemoteAgent.start(applicationContext)
        // Registers the tablet if needed and refreshes the "approval required" setting.
        DeviceLicense.checkAsync(this) { _ -> }
        render(true)
    }

    override fun onResume() {
        super.onResume()
        Access.addListener(accessListener)
        Access.evaluate(this)
        render(false)
    }

    override fun onPause() {
        Access.removeListener(accessListener)
        super.onPause()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun isDark() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun render(force: Boolean) {
        val level = Access.level(this)
        val key = level.name + Access.ALL.joinToString("") { if (Access.can(this, it)) "1" else "0" } +
            (if (RemoteAgent.isRemoteLiveEnabled(this)) "L" else "l") + (if (isDark()) "d" else "n")
        if (!force && key == lastKey) {
            if (level == Access.Level.ACTIVE) refresh()
            return
        }
        lastKey = key
        if (level == Access.Level.ACTIVE) buildMain() else buildAccessScreen(level)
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
            // lock: body, shackle and keyhole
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
        val dark = isDark()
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
        root.setPadding(dp(22), dp(36), dp(22), dp(28))

        val brand = TextView(this)
        brand.text = "SIS Assistant"
        brand.textSize = 15f
        brand.setTypeface(null, Typeface.BOLD)
        brand.setTextColor(muted)
        brand.letterSpacing = 0.12f
        root.addView(brand)

        val shield = ShieldView(this, accent)
        root.addView(shield, LinearLayout.LayoutParams(dp(128), dp(144)).apply { topMargin = dp(22); bottomMargin = dp(10) })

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
        msg.setPadding(0, dp(10), 0, dp(18))
        root.addView(msg)

        // details card
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(18), dp(16), dp(18), dp(16))
        val boxBg = GradientDrawable()
        boxBg.setColor(card)
        boxBg.cornerRadius = dp(18).toFloat()
        box.background = boxBg
        fun row(label: String, value: String, valueColor: Int = ink): TextView {
            val l = TextView(this)
            l.text = label
            l.textSize = 12f
            l.setTextColor(muted)
            box.addView(l)
            val v = TextView(this)
            v.text = value
            v.textSize = 16f
            v.setTextColor(valueColor)
            v.setPadding(0, 0, 0, dp(10))
            box.addView(v)
            return v
        }
        row("Device ID", DeviceLicense.deviceId(this).ifBlank { "unknown" })
        row("Status", Access.statusWord(level), accent)
        val ts = Access.lastSyncMs(this)
        row("Last synchronized", if (ts > 0) DateFormat.getDateTimeInstance().format(Date(ts)) else "Never")
        root.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val result = TextView(this)
        result.textSize = 13f
        result.setTextColor(muted)
        result.gravity = Gravity.CENTER
        result.setPadding(0, dp(14), 0, dp(6))
        root.addView(result)

        val btn = Button(this)
        btn.text = "Check Access Status"
        btn.isAllCaps = false
        btn.textSize = 16f
        btn.setTextColor(Color.WHITE)
        val bb = GradientDrawable()
        bb.setColor(0xFF2457D6.toInt())
        bb.cornerRadius = dp(14).toFloat()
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
        root.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(6) })

        info = null
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bg)
            addView(root)
        })
    }

    // =========================================================================================
    // main screen for an authorized tablet: only what the administrator allows
    // =========================================================================================

    private fun denied(what: String) {
        Toast.makeText(this, what + " is not allowed on this tablet (administrator setting).", Toast.LENGTH_LONG).show()
        render(true)
    }

    private fun buildMain() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(16), dp(16), dp(16))

        val title = TextView(this)
        title.text = "SIS Assistant"
        title.textSize = 26f
        title.setTypeface(null, Typeface.BOLD)
        title.setTextColor(0xFF1D4ED8.toInt())
        root.addView(title)
        val sub = TextView(this)
        sub.text = "Marks entry assistant for the SIS app: Monthly Test and SBA"
        sub.textSize = 13f
        sub.setPadding(0, 0, 0, dp(16))
        root.addView(sub)

        val infoView = TextView(this)
        infoView.textSize = 15f
        info = infoView
        root.addView(infoView)

        fun addButton(label: String, action: () -> Unit) {
            val b = Button(this)
            b.text = label
            b.isAllCaps = false
            b.setOnClickListener { action() }
            root.addView(b)
        }
        fun addNote(text: String) {
            val t = TextView(this)
            t.text = text
            t.textSize = 13f
            t.setPadding(0, dp(6), 0, dp(6))
            root.addView(t)
        }

        if (Access.can(this, Access.P_IMPORT_MONTHLY)) addButton("1. Import Monthly Test CSV") {
            if (Access.can(this, Access.P_IMPORT_MONTHLY)) pickCsv(false) else denied("Monthly Test CSV import")
        }
        if (Access.can(this, Access.P_IMPORT_SBA)) addButton("2. Import SBA CSV") {
            if (Access.can(this, Access.P_IMPORT_SBA)) pickCsv(true) else denied("SBA CSV import")
        }
        addButton("3. Enable Accessibility (SIS Assistant)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        addButton("4. Disable battery optimization") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        if (Access.can(this, Access.P_SAVE_REPORT)) addButton("5. Save report (Downloads)") {
            if (!Access.can(this, Access.P_SAVE_REPORT)) {
                denied("Saving reports")
            } else {
                val tag = if (Store.scope.isEmpty()) "monthly" else Store.scope
                val ok = Exporter.saveText(this, Report.build(this), "sis_report_" + tag + "_" + Exporter.stamp() + ".csv")
                Toast.makeText(
                    this,
                    if (ok) "Report for \"" + Store.scopeLabel() + "\" saved in Downloads/SISHelper" else "Could not save the report",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        if (Access.can(this, Access.P_FLOAT)) addButton("Show panel") {
            val svc = HelperService.instance
            if (svc != null) svc.reopenPanel()
            else Toast.makeText(this, "First enable SIS Assistant in Accessibility settings", Toast.LENGTH_LONG).show()
        }

        // Remote live uploads: the administrator must allow it; the person at the tablet can still keep it OFF.
        if (Access.can(this, Access.P_REMOTE_LIVE)) {
            val remoteBtn = Button(this)
            remoteBtn.isAllCaps = false
            fun refreshRemoteBtn() {
                remoteBtn.text = if (RemoteAgent.isRemoteLiveEnabled(this)) "Remote live uploads: ON (tap to turn OFF)"
                else "Remote live uploads: OFF (tap to allow)"
            }
            remoteBtn.setOnClickListener {
                if (RemoteAgent.isRemoteLiveEnabled(this)) {
                    RemoteAgent.setRemoteLiveEnabled(this, false)
                    refreshRemoteBtn()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Allow remote live uploads?")
                        .setMessage("The administrator will be able to start a LIVE marks upload on this tablet from the dashboard (after typing a confirmation there). Dry Run never needs this. Turn it ON only while you are present and the SIS app is ready.")
                        .setPositiveButton("Allow") { _, _ -> RemoteAgent.setRemoteLiveEnabled(this, true); refreshRemoteBtn() }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            refreshRemoteBtn()
            root.addView(remoteBtn)
        } else {
            addNote("Remote live uploads: disabled by the administrator")
        }

        addNote("Local control panel: " + if (Access.can(this, Access.P_LOCAL_PANEL)) "allowed by the administrator" else "not allowed (progress only)")

        if (Access.can(this, Access.P_RESET)) addButton("Reset progress...") {
            if (!Access.can(this, Access.P_RESET)) {
                denied("Resetting progress")
            } else {
                val items = arrayOf("Monthly Test", "SBA - 1st Term", "SBA - 2nd Term", "SBA - Final Term")
                val scopes = arrayOf("", "sba1", "sba2", "sba3")
                AlertDialog.Builder(this)
                    .setTitle("Reset which progress?")
                    .setItems(items) { _, which ->
                        AlertDialog.Builder(this)
                            .setMessage("All OK/FAIL progress and records for \"" + items[which] + "\" will be cleared. Continue?")
                            .setPositiveButton("Yes") { _, _ -> Store.resetProgress(this, scopes[which]); refresh() }
                            .setNegativeButton("No", null)
                            .show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        val help = TextView(this)
        help.textSize = 13f
        help.text = "\nHow to use:\n" +
            "1) Import the CSV for the tab you need (Monthly Test or SBA).\n" +
            "2) Press Start on the floating panel, or let the administrator start the job from the dashboard. SIS Assistant opens the SIS app and goes to Students > Search Students by itself.\n" +
            "3) Press \"Dry\" first: it fills the student but does not save.\n" +
            "4) If something goes wrong: Stop, then Log, and send the file from Downloads/SISHelper.\n\n" +
            "SBA CSV: the first 8 columns are the same as the Monthly Test CSV (roll, name_form, father_form, form_b, section, name_sis, father_sis, group). " +
            "After them add one column per subject, named like the subject in SIS. Put one term's marks in a file at a time and use A for absent."
        root.addView(help)

        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }

    private fun refresh() {
        val view = info ?: return
        val svc = if (HelperService.instance != null) "ON" else "OFF (enable it in Accessibility settings)"
        val sb = StringBuilder()
        sb.append("Device status: ").append(Access.statusWord(Access.level(this))).append('\n')
        sb.append("Monthly Test students: ").append(Store.totalFor(this, false)).append('\n')
        sb.append("SBA students: ").append(Store.totalFor(this, true)).append('\n')
        sb.append("Panel tab: ").append(Store.scopeLabel()).append('\n')
        sb.append("OK: ").append(Store.okCount(this)).append("   FAIL: ").append(Store.failCount(this)).append('\n')
        val k = Report.counts(this)
        sb.append("Existing before app: ").append(k.pre).append("   New: ").append(k.added)
            .append("   Updated: ").append(k.updated).append('\n')
        sb.append("Pending: ").append(k.pending).append("   No marks: ").append(k.noMarks).append('\n')
        sb.append("Accessibility service: ").append(svc).append('\n')
        sb.append(RemoteAgent.statusLine()).append('\n')
        if (!Access.permissionsSet(this)) sb.append("The administrator has not granted any feature to this tablet yet.\n")
        view.text = sb.toString()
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
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == 1 && resultCode == RESULT_OK && uri != null) {
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                val n = Store.importCsv(this, text, pickingSba)   // refuses when the administrator disabled it
                Toast.makeText(
                    this,
                    "$n students imported for " + (if (pickingSba) "SBA" else "Monthly Test"),
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: SecurityException) {
                Toast.makeText(this, e.message ?: "Import not allowed", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Import error: " + e.message, Toast.LENGTH_LONG).show()
            }
            refresh()
        }
    }
}
