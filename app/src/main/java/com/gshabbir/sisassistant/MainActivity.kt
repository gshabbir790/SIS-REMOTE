package com.gshabbir.sisassistant

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var info: TextView
    private var pickingSba = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Verify the tablet before exposing SIS Assistant functions.
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(pad, pad, pad, pad)

        val title = TextView(this)
        title.text = "SIS Assistant"
        title.textSize = 26f
        title.setTypeface(null, android.graphics.Typeface.BOLD)
        title.setTextColor(0xFF1D4ED8.toInt())
        root.addView(title)
        val sub = TextView(this)
        sub.text = "Marks entry assistant for the SIS app: Monthly Test and SBA"
        sub.textSize = 13f
        sub.setPadding(0, 0, 0, pad)
        root.addView(sub)

        info = TextView(this)
        info.textSize = 15f
        root.addView(info)

        fun addButton(label: String, action: () -> Unit) {
            val b = Button(this)
            b.text = label
            b.isAllCaps = false
            b.setOnClickListener { action() }
            root.addView(b)
        }
        addButton("1. Import Monthly Test CSV") { pickCsv(false) }
        addButton("2. Import SBA CSV") { pickCsv(true) }
        addButton("3. Enable Accessibility (SIS Assistant)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        addButton("4. Disable battery optimization") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        addButton("5. Save report (Downloads)") {
            val tag = if (Store.scope.isEmpty()) "monthly" else Store.scope
            val ok = Exporter.saveText(this, Report.build(this), "sis_report_" + tag + "_" + Exporter.stamp() + ".csv")
            Toast.makeText(
                this,
                if (ok) "Report for \"" + Store.scopeLabel() + "\" saved in Downloads/SISHelper" else "Could not save the report",
                Toast.LENGTH_LONG
            ).show()
        }
        addButton("Show panel") {
            val svc = HelperService.instance
            if (svc != null) svc.reopenPanel()
            else Toast.makeText(this, "First enable SIS Assistant in Accessibility settings", Toast.LENGTH_LONG).show()
        }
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
        val localBtn = Button(this)
        localBtn.isAllCaps = false
        fun refreshLocalBtn() {
            localBtn.text = if (RemoteAgent.isLocalControlsEnabled(this)) "Local control panel: ON (tap to hide)"
                else "Local control panel: OFF (progress only)"
        }
        localBtn.setOnClickListener {
            RemoteAgent.setLocalControlsEnabled(this, !RemoteAgent.isLocalControlsEnabled(this))
            refreshLocalBtn()
        }
        refreshLocalBtn()
        root.addView(localBtn)
        addButton("Reset progress...") {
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
        val help = TextView(this)
        help.textSize = 13f
        help.text = "\nHow to use:\n" +
            "1) Import the CSV for the tab you need (Monthly Test or SBA).\n" +
            "2) Open the SIS app: Students > Search Students (the screen with the Form-B box).\n" +
            "3) On the floating panel choose a tab: Monthly Test or SBA.\n" +
            "4) SBA only: choose the term (1st / 2nd / Final). Only that term is uploaded, and a second tap on \u25B6 is needed to confirm.\n" +
            "5) Press \"Dry\" first: it fills the first student but does not save. Check the screen and save it yourself.\n" +
            "6) Then \u25B6 5, and \u25B6 All. Use \"Rerun Failed\" to retry only the students that failed.\n" +
            "7) If something goes wrong: Stop, then Log, and send the file from Downloads/SISHelper.\n\n" +
            "SBA CSV: the first 8 columns are the same as the Monthly Test CSV (roll, name_form, father_form, form_b, section, name_sis, father_sis, group). " +
            "After them add one column per subject, named like the subject in SIS (English, Urdu, Maths, Islamiyat, Translation of Holy Quran, Social Studies, General Science, Computer ...). " +
            "Put one term's marks in a file at a time and use A for absent.\n\n" +
            "The panel can be dragged. \"\u2013\" turns it into a small \"SIS\" button on the screen edge (tap it to open again). \"\u2715\" hides it (use \"Show panel\" here to bring it back)."
        root.addView(help)
        setContentView(ScrollView(this).apply { addView(root) })
        RemoteAgent.start(applicationContext)
        DeviceLicense.checkAsync(this) { result ->
            if (!result.allowed) showLicenseGate(result.deviceId, result.message)
        }
    }

    private fun showLicenseGate(deviceId: String, message: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (22 * resources.displayMetrics.density).toInt()
            setPadding(p,p,p,p)
            setBackgroundColor(0xFFF5F7FB.toInt())
        }
        val heading = TextView(this).apply {
            text = "SIS Assistant – Device approval"
            textSize = 22f
            setTextColor(0xFF173B70.toInt())
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val detail = TextView(this).apply {
            text = "$message\n\nDevice ID:\n$deviceId\n\nPlease send this ID to the SIS Assistant administrator. This screen will recheck after you tap Check again."
            textSize = 15f
            setPadding(0,24,0,24)
        }
        val retry = Button(this).apply {
            text = "Check again"
            setOnClickListener {
                isEnabled = false
                DeviceLicense.checkAsync(this@MainActivity) { r ->
                    isEnabled = true
                    if (r.allowed) recreate() else detail.text =
                        "${r.message}\n\nDevice ID:\n${r.deviceId}"
                }
            }
        }
        box.addView(heading); box.addView(detail); box.addView(retry)
        setContentView(ScrollView(this).apply { addView(box) })
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val svc = if (HelperService.instance != null) "ON" else "OFF (enable it in Accessibility settings)"
        val sb = StringBuilder()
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
        info.text = sb.toString()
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
                val n = Store.importCsv(this, text, pickingSba)
                Toast.makeText(
                    this,
                    "$n students imported for " + (if (pickingSba) "SBA" else "Monthly Test"),
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Import error: " + e.message, Toast.LENGTH_LONG).show()
            }
            refresh()
        }
    }
}
