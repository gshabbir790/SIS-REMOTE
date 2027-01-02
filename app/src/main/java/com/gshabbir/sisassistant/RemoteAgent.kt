package com.gshabbir.sisassistant

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import java.util.concurrent.Executors

/**
 * Receives commands from the central dashboard through Firestore and runs them on the existing
 * automation engine (HelperService / Runner).
 *
 * Guarantees
 *  - Only commands addressed to this tablet's verified Firebase UID are ever delivered (rules).
 *  - A command is executed at most once: it is claimed with a Firestore transaction
 *    (queued -> accepted). Any other state means "somebody already took it" and it is skipped.
 *    A listener reconnect therefore cannot execute it twice.
 *  - Commands expire server-side (the rules refuse "accepted" after expiresAt), and a START /
 *    DRY_RUN found when this process (re)attaches is rejected instead of run after a restart.
 *  - One active job per tablet; STOP is always honoured.
 *  - Progress comes from the Runner's real counters. No student name, roll number, Form-B or mark
 *    is ever sent to Firebase: only counts, CSV row positions and anonymous outcome codes.
 *
 * Threading: all agent state is touched on the main thread. Runner callbacks arrive on the runner
 * thread and only call thread-safe Firestore APIs or post back to the main thread.
 */
object RemoteAgent {
    private const val HEARTBEAT_IDLE_MS = 60_000L
    private const val HEARTBEAT_BUSY_MS = 20_000L
    private const val PROGRESS_MIN_MS = 3_000L
    private const val STAGE_MIN_MS = 2_000L
    private const val STOP_WAIT_MS = 20_000L
    private const val LAUNCH_TIMEOUT_MS = 15_000L
    private const val ERROR_TTL_MS = 30 * 60_000L
    private const val PREFS = "remote_agent"

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var app: Context
    private var started = false
    private var connecting = false
    private var uid = ""
    private var deviceId = ""
    private var device: DeviceLicense.DeviceState? = null
    private var deviceListener: ListenerRegistration? = null
    private var cmdListener: ListenerRegistration? = null
    private var initialBatch = true
    private var csvListener: ListenerRegistration? = null
    private val csvInFlight = HashSet<String>()

    private val inFlight = HashSet<String>()
    private val queue = java.util.ArrayDeque<Pair<DocumentSnapshot, Boolean>>()
    private var processing = false

    @Volatile private var active: Job? = null
    private var lastError = ""
    private var lastErrorAt = 0L
    private var hbPending = false
    @Volatile private var lastHbOkAt = 0L
    private var hbPendingSince = 0L

    private fun db() = FirebaseFirestore.getInstance()
    private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // =====================================================================================
    // public API
    // =====================================================================================

    /** Idempotent. Called from the Accessibility service and from the main screen. */
    fun start(context: Context) {
        main.post {
            if (started) return@post
            started = true
            app = context.applicationContext
            main.postDelayed(tick, 1_500)
            connect()
        }
    }

    /** The Accessibility service connected or disconnected: report it right away. */
    fun onAccessibilityChanged(on: Boolean) {
        main.post {
            if (!started) return@post
            if (!on) recordError("Accessibility service was turned OFF")
            writeHeartbeat()
        }
    }

    /** Local opt-in: a remote LIVE upload is refused unless the tablet's owner switched this on. */
    fun isRemoteLiveEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("remote_live", true)

    fun setRemoteLiveEnabled(context: Context, on: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("remote_live", on).apply()
        main.post { if (started) writeHeartbeat() }
    }

    /** Local opt-in: show the full control panel on the tablet even though it is remotely managed. */
    fun isLocalControlsEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("local_controls", false)

    fun setLocalControlsEnabled(context: Context, on: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("local_controls", on).apply()
    }

    /** True when this tablet is approved and bound, so the panel shows progress only. */
    fun isManaged(): Boolean = started && device?.approved == true

    /** Real counters of the job started by a remote command (null when none is running). */
    data class Progress(
        val label: String, val dry: Boolean, val total: Int, val processed: Int,
        val ok: Int, val failed: Int, val skipped: Int, val paused: Boolean, val stage: String
    )

    /** Plain-language name of a workflow stage reported by the Runner. */
    fun stageLabel(code: String): String = when (code) {
        "starting" -> "Starting student"
        "search_screen" -> "Opening search screen"
        "searching" -> "Searching student"
        "opening_record" -> "Opening student record"
        "verifying_identity" -> "Verifying student identity"
        "selecting_term" -> "Selecting term"
        "selecting_month" -> "Selecting year and month"
        "marks" -> "Checking existing marks and entering data"
        "saving" -> "Saving"
        "verifying_save" -> "Verifying saved record"
        "returning" -> "Returning to search"
        "paused" -> "Paused"
        "resuming" -> "Resuming: re-checking the SIS screen"
        "waiting_screen" -> "Waiting for the screen to load (slow connection)"
        else -> ""
    }

    fun currentProgress(): Progress? = active?.snapshot()

    /** Short summary of the last remote job, shown on the panel while idle. */
    @Volatile var lastOutcome: String = ""

    fun idleText(): String = if (lastOutcome.isNotEmpty()) lastOutcome else statusLine()

    /** True when the last status write reached the server in the last 2.5 minutes. */
    fun isConnected(): Boolean = System.currentTimeMillis() - lastHbOkAt < 150_000L

    /** One line for the main screen. */
    fun statusLine(): String {
        if (!started) return "Remote management: starting"
        val st = device ?: return "Remote management: connecting" + (if (lastError.isNotEmpty()) " ($lastError)" else "")
        if (!st.approved) return "Remote management: " + st.message
        return if (active != null || HelperService.instance?.isRunnerBusy() == true)
            "Remote management: connected, job running" else "Remote management: connected"
    }

    // =====================================================================================
    // connection / registration
    // =====================================================================================

    private val tick = object : Runnable {
        override fun run() {
            try { onTick() } catch (_: Exception) { }
            val busy = active != null || HelperService.instance?.isRunnerBusy() == true
            main.postDelayed(this, if (busy) HEARTBEAT_BUSY_MS else HEARTBEAT_IDLE_MS)
        }
    }

    private val sentVerification = HashMap<String, String>()

    /** Sends verification progress and the same .xlsx the tablet saves, whenever the count changes. */
    private fun uploadVerification() {
        val st = device ?: return
        if (!st.boundToThisUid || !st.approved) return
        for (kind in listOf("monthly", "sba")) try {
            val total: Int
            val done: Int
            if (kind == "monthly") {
                total = Verification.master(app).length()
                done = Verification.records(app).length()
            } else {
                val list = SbaVerification.students(app)
                total = list.size
                done = list.count { SbaVerification.get(app, it)?.optString("status") == "READ" }
            }
            val sig = "${st.schoolId}/$done/$total"
            if (total == 0 || sentVerification[kind] == sig) continue
            val buf = java.io.ByteArrayOutputStream()
            val ok = if (done == 0) false else if (kind == "monthly")
                Verification.export(app, if (done >= total) "completed" else "partial", buf)
            else SbaVerification.export(app, buf)
            val m = hashMapOf<String, Any>("ownerUid" to uid, "deviceId" to deviceId, "schoolId" to st.schoolId,
                "kind" to kind, "done" to done, "total" to total, "updatedAt" to FieldValue.serverTimestamp())
            if (ok && buf.size() < 900_000) m["file"] = com.google.firebase.firestore.Blob.fromBytes(buf.toByteArray())
            sentVerification[kind] = sig
            db().collection("sis_verification").document(deviceId + "_" + kind).set(m)
                .addOnFailureListener { sentVerification.remove(kind) }
        } catch (e: Exception) { recordError("Verification upload: " + e.javaClass.simpleName) }
    }

    private var listListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var listBusy = false

    /** The dashboard writes requestedAt; this tablet answers once with the CSV. */
    private fun watchListRequest() {
        if (listListener != null || device?.boundToThisUid != true) return
        val ref = db().collection("sis_student_lists").document(deviceId)
        listListener = ref.addSnapshotListener { snap, err ->
            if (err != null) { listListener?.remove(); listListener = null; return@addSnapshotListener }
            val st = device ?: return@addSnapshotListener
            val asked = snap?.getLong("requestedAt") ?: return@addSnapshotListener
            if (listBusy || asked == snap.getLong("doneRequest") || System.currentTimeMillis() - asked > 600_000L) return@addSnapshotListener
            fun reply(status: String, extra: Map<String, Any> = emptyMap()) {
                ref.set(hashMapOf<String, Any>("ownerUid" to uid, "status" to status, "doneRequest" to asked) + extra,
                    com.google.firebase.firestore.SetOptions.merge())
            }
            val svc = HelperService.instance
            if (!st.boundToThisUid || !st.approved || !Access.isActive(app)) return@addSnapshotListener
            if (svc == null) { reply("Accessibility is OFF on the tablet"); return@addSnapshotListener }
            if (active != null || svc.isRunnerBusy()) { reply("Tablet is busy with a job"); return@addSnapshotListener }
            listBusy = true
            ref.set(hashMapOf("status" to "Reading list on the tablet"), com.google.firebase.firestore.SetOptions.merge())
            Thread {
                try {
                    val r = StudentList.fetch(svc)
                    reply("ready", mapOf("csv" to r.csv, "count" to r.count, "missing" to r.missing, "title" to r.title))
                } catch (e: Exception) {
                    reply("Failed: " + (e.message ?: e.javaClass.simpleName))
                } finally { listBusy = false }
            }.start()
        }
    }

    private fun onTick() {
        Access.evaluate(app)   // lease expiry is time-based: notice it even when offline
        enforceNow()
        if (device == null) { connect(); return }
        if (deviceListener == null) attachDeviceListener()
        if (device?.boundToThisUid == true && cmdListener == null) attachCommandListener()
        if (device?.boundToThisUid == true && csvListener == null) attachTransferListener()
        writeHeartbeat()
        uploadVerification()
        watchListRequest()
        active?.touch()
        rescanQueued()
    }

    private fun connect() {
        if (connecting) return
        connecting = true
        worker.execute {
            try {
                val st = DeviceLicense.register(app)
                DeviceLicense.refreshDescriptiveFields(app, st)
                main.post { connecting = false; onRegistered(st) }
            } catch (e: Exception) {
                val msg = DeviceLicense.describeError(e)
                main.post { connecting = false; recordError(msg) }
            }
        }
    }

    private fun onRegistered(st: DeviceLicense.DeviceState) {
        uid = st.uid
        deviceId = st.deviceId
        device = st
        attachDeviceListener()
        if (st.boundToThisUid) {
            attachCommandListener()
            recoverInterruptedRun()
        }
        writeHeartbeat()
    }

    /** Live view of our own device record: approval, lock, school assignment, binding. */
    private fun attachDeviceListener() {
        deviceListener?.remove()
        deviceListener = db().collection("sis_devices").document(deviceId).addSnapshotListener { snap, err ->
            if (err != null) {
                recordError("Device listener: " + err.code.name)
                deviceListener?.remove()
                deviceListener = null           // re-attached by the next tick
                return@addSnapshotListener
            }
            if (snap != null && snap.exists()) onDeviceDoc(snap)
            else if (snap != null && !snap.metadata.isFromCache) onDeviceDeleted()
        }
    }

    private fun onDeviceDoc(snap: DocumentSnapshot) {
        val before = device
        val st = DeviceLicense.stateFrom(deviceId, uid, snap)
        device = st
        // The administrator's decision (status + per-feature permissions + lease) goes to the single authority.
        val perms = HashMap<String, Boolean>()
        val rawPerms = snap.get("perms") as? Map<*, *>
        if (rawPerms != null) for (k in Access.ALL) perms[k] = rawPerms[k] == true
        val accessChanged = Access.onServerState(
            app, snap.getString("status") ?: "pending", snap.getBoolean("allowed") == true, st.boundToThisUid,
            perms, (snap.getLong("leaseHours") ?: 24L).toInt(), snap.getLong("authSeq") ?: 0L,
            snap.metadata.isFromCache, false
        )
        if (st.boundToThisUid && cmdListener == null) { attachCommandListener(); recoverInterruptedRun() }
        if (!st.boundToThisUid && cmdListener != null) { cmdListener?.remove(); cmdListener = null }
        if (!st.boundToThisUid && csvListener != null) { csvListener?.remove(); csvListener = null }
        enforceNow()
        // Acknowledge quickly so the dashboard can show that the change was really applied on the tablet.
        if (accessChanged || before?.approved != st.approved || before?.schoolId != st.schoolId) writeHeartbeat(true)
    }

    /** Stops a running job at once when authorization is withdrawn (locked, revoked, lease expired). */
    private fun enforceNow() {
        val reason = Access.stopReasonIfBlocked(app) ?: return
        val svc = HelperService.instance
        if (svc != null && svc.isRunnerBusy()) {
            svc.requestStop(reason)
            recordError(reasonText(reason) ?: "Access was withdrawn; the running job was stopped")
        }
    }

    /** The administrator deleted this device. It can only come back as PENDING and needs explicit approval. */
    private fun onDeviceDeleted() {
        Access.onServerState(app, "revoked", false, false, emptyMap(), 24, 0L, false, true)
        enforceNow()
        cmdListener?.remove(); cmdListener = null
        csvListener?.remove(); csvListener = null
        deviceListener?.remove(); deviceListener = null
        device = null
        recordError("Access was revoked: this device was removed by the administrator")
        main.postDelayed({ connect() }, 5_000)
    }

    /** "Check Access Status": ask the server right now. */
    fun checkNow(cb: (String) -> Unit) {
        main.post {
            if (!started) {
                cb("Starting\u2026")
            } else if (deviceId.isEmpty() || device == null) {
                connect()
                cb("Contacting the server\u2026")
            } else {
                db().collection("sis_devices").document(deviceId).get(Source.SERVER)
                    .addOnSuccessListener { snap ->
                        if (snap.exists()) onDeviceDoc(snap) else onDeviceDeleted()
                        cb("Updated: " + Access.statusWord(Access.level(app)))
                    }
                    .addOnFailureListener { cb("Could not reach the server. Check the internet connection.") }
            }
        }
    }

    // =====================================================================================
    // command intake
    // =====================================================================================

    private fun attachCommandListener() {
        cmdListener?.remove()
        initialBatch = true
        val q = db().collection("sis_commands")
            .whereEqualTo("targetUid", uid)
            .whereEqualTo("status", "queued")
        cmdListener = q.addSnapshotListener { snap, err ->
            if (err != null) {
                recordError("Command listener: " + err.code.name)
                cmdListener?.remove()
                cmdListener = null              // re-attached by the next tick
                return@addSnapshotListener
            }
            if (snap == null) return@addSnapshotListener
            val initial = initialBatch
            if (!snap.metadata.isFromCache) initialBatch = false
            for (ch in snap.documentChanges) {
                if (ch.type == DocumentChange.Type.ADDED || ch.type == DocumentChange.Type.MODIFIED) enqueue(ch.document, initial)
            }
        }
        attachTransferListener()
    }

    // =====================================================================================
    // student CSV transfer (dashboard -> this tablet)
    // =====================================================================================

    private fun attachTransferListener() {
        csvListener?.remove()
        csvListener = db().collection("sis_csv_transfers")
            .whereEqualTo("targetUid", uid)
            .whereEqualTo("status", "queued")
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    recordError("CSV listener: " + err.code.name)
                    csvListener?.remove()
                    csvListener = null          // re-attached by the next tick
                    return@addSnapshotListener
                }
                if (snap == null) return@addSnapshotListener
                for (ch in snap.documentChanges) {
                    if (ch.type == DocumentChange.Type.ADDED || ch.type == DocumentChange.Type.MODIFIED) handleTransfer(ch.document)
                }
            }
    }

    private fun validateTransfer(doc: DocumentSnapshot, text: String, kind: String): String? {
        val st = device ?: return "Device record is not loaded yet"
        if (!st.approved) return "Device is not approved, is locked, or its license expired"
        if (doc.getString("deviceId") != deviceId) return "CSV is addressed to a different device"
        if (doc.getString("targetUid") != uid) return "CSV is addressed to a different installation"
        if (st.schoolId.isBlank() || doc.getString("schoolId") != st.schoolId) return "Wrong school: the CSV is for a different school than the one assigned to this device"
        if (kind.startsWith("verify_")) {
            if (kind != "verify_monthly" && kind != "verify_sba") return "Unknown CSV kind"
            if (!Access.can(app, if (kind == "verify_sba") Access.P_IMPORT_SBA else Access.P_IMPORT_MONTHLY))
                return "CSV import is disabled by the administrator"
            if (active != null || HelperService.instance?.isRunnerBusy() == true) return "A job is running: CSV import refused"
            return try {
                val n = Table.people(Store.parseCsv(text)).size
                if (n in 1..3000) null else "The list needs 1 to 3000 students"
            } catch (e: IllegalArgumentException) { e.message }
        }
        if (kind != "monthly" && kind != "sba") return "Unknown CSV kind"
        if (kind == "sba" && !Access.can(app, Access.P_IMPORT_SBA)) return "SBA CSV import is disabled by the administrator"
        if (kind == "monthly" && !Access.can(app, Access.P_IMPORT_MONTHLY)) return "Monthly Test CSV import is disabled by the administrator"
        if (active != null || HelperService.instance?.isRunnerBusy() == true) return "A job is running: CSV import refused"
        val rows = Store.parseCsv(text)
        if (rows.size < 2) return "The CSV has no student rows"
        if (rows.size > 3001) return "The CSV has too many rows"
        try { Columns.normalize(rows) } catch (e: IllegalArgumentException) { return e.message }
        return null
    }

    /**
     * Imports a CSV. The server write that marks it imported (and blanks its content) is acknowledged
     * FIRST, so it is imported at most once and never after it expired; only then is the file stored.
     */
    private fun handleTransfer(doc: DocumentSnapshot) {
        val id = doc.id
        if (doc.getString("status") != "queued" || !csvInFlight.add(id)) return
        val text = doc.getString("content") ?: ""
        val kind = doc.getString("kind") ?: ""
        val reason = validateTransfer(doc, text, kind)
        if (reason != null) {
            finishTransfer(id, "rejected", reason, null) { csvInFlight.remove(id) }
            return
        }
        val students = Store.parseCsv(text).size - 1
        val result = HashMap<String, Any>()
        result["students"] = students
        result["kind"] = kind
        finishTransfer(id, "imported", null, result) { ok ->
            if (ok) {
                try {
                    when (kind) {
                        "verify_sba" -> SbaVerification.importFile(app, text.toByteArray(Charsets.UTF_8))
                        "verify_monthly" -> Verification.importMaster(app, Verification.parseMaster(text.toByteArray(Charsets.UTF_8)))
                        else -> Store.importCsv(app, text, kind == "sba")
                    }
                    lastError = ""
                    lastErrorAt = 0L
                } catch (e: Exception) {
                    recordError("CSV import failed after acknowledgement: " + e.javaClass.simpleName)
                }
                writeHeartbeat()
            }
            csvInFlight.remove(id)
        }
    }

    private fun finishTransfer(id: String, status: String, error: String?, result: Map<String, Any>?, cb: (Boolean) -> Unit) {
        val m = HashMap<String, Any>()
        m["status"] = status
        m["content"] = ""                       // student data is erased from the server
        m["updatedAt"] = FieldValue.serverTimestamp()
        m["completedAt"] = FieldValue.serverTimestamp()
        if (result != null) m["result"] = result
        if (error != null) m["errorMessage"] = error.take(480)
        db().collection("sis_csv_transfers").document(id).update(m)
            .addOnSuccessListener { cb(true) }
            .addOnFailureListener { cb(false) }
    }

    /** Safety net for a dropped listener or a missed event. */
    private fun rescanQueued() {
        if (uid.isEmpty() || device?.boundToThisUid != true) return
        db().collection("sis_csv_transfers")
            .whereEqualTo("targetUid", uid)
            .whereEqualTo("status", "queued")
            .get(Source.SERVER)
            .addOnSuccessListener { qs -> for (d in qs.documents) handleTransfer(d) }
        db().collection("sis_commands")
            .whereEqualTo("targetUid", uid)
            .whereEqualTo("status", "queued")
            .get(Source.SERVER)
            .addOnSuccessListener { qs -> for (d in qs.documents) enqueue(d, false) }
    }

    private fun enqueue(doc: DocumentSnapshot, initial: Boolean) {
        if (!inFlight.add(doc.id)) return
        queue.addLast(doc to initial)
        drain()
    }

    private fun drain() {
        if (processing) return
        val next = queue.pollFirst() ?: return
        processing = true
        handle(next.first, next.second) {
            inFlight.remove(next.first.id)
            processing = false
            drain()
        }
    }

    // =====================================================================================
    // command handling
    // =====================================================================================

    private fun num(v: Any?): Int? = (v as? Number)?.toInt()

    private fun handle(doc: DocumentSnapshot, initial: Boolean, done: () -> Unit) {
        val id = doc.id
        val cmd = doc.data
        if (cmd == null || doc.getString("status") != "queued") { done(); return }
        val type = cmd["type"] as? String ?: ""

        val exp = doc.getTimestamp("expiresAt")
        if (exp != null && Timestamp.now().seconds >= exp.seconds) {
            claim(id, "expired", "Command expired before the tablet processed it") { done() }
            return
        }
        val reason = validate(cmd, type)
        if (reason != null) {
            claim(id, "rejected", reason) { done() }
            return
        }
        // A job command that was already waiting when this process attached is not run after a
        // restart or reconnect: the administrator must send it again.
        if (initial && (type == "START" || type == "DRY_RUN" || type.startsWith("VERIFY"))) {
            claim(id, "rejected", "This tablet restarted or reconnected before the command was accepted. Send it again.") { done() }
            return
        }
        when (type) {
            "STATUS", "SYNC" -> claim(id, "accepted", null) { ok ->
                if (!ok) { done() } else {
                    if (type == "SYNC") active?.flush()
                    writeHeartbeat(true) { sent ->
                        if (sent) finishCommand(id, "completed", statusResult(), null)
                        else finishCommand(id, "failed", null, "Could not write the status to Firestore")
                        done()
                    }
                }
            }
            "PAUSE" -> claim(id, "accepted", null) { ok ->
                if (!ok) { done() } else handlePause(id, done)
            }
            "RESUME" -> claim(id, "accepted", null) { ok ->
                if (!ok) { done() } else handleResume(id, done)
            }
            "STOP" -> claim(id, "accepted", null) { ok ->
                if (!ok) { done() } else handleStop(id, done)
            }
            "VERIFY", "VERIFY_EXPORT", "VERIFY_CLEAR" -> claim(id, "accepted", null) { ok ->
                if (ok) handleVerify(id, cmd, type)
                done()
            }
            else -> claim(id, "accepted", null) { ok ->
                if (!ok) { done() } else launchJob(id, cmd, type == "DRY_RUN", done)
            }
        }
    }

    /** Returns a rejection reason, or null when the command may run. */
    private fun validate(cmd: Map<String, Any?>, type: String): String? {
        val st = device ?: return "Device record is not loaded yet"
        if (!st.boundToThisUid) return "This tablet is not bound to this installation"
        if (!st.approved) return "Device is not approved, is locked, or its license expired"
        if (!Access.isActive(app) && type != "STOP") return "This tablet is not authorized: " + Access.statusWord(Access.level(app))
        if (cmd["deviceId"] != deviceId) return "Command is addressed to a different device"
        if (cmd["targetUid"] != uid) return "Command is addressed to a different installation"
        if (st.schoolId.isBlank()) return "No school is assigned to this device"
        if (cmd["schoolId"] != st.schoolId) return "Wrong school: the command is for a different school than the one assigned to this device"
        if (type !in listOf("STATUS", "SYNC", "STOP", "PAUSE", "RESUME", "START", "DRY_RUN", "VERIFY", "VERIFY_EXPORT", "VERIFY_CLEAR")) return "Unknown command type"

        if (type == "STOP" || type == "PAUSE" || type == "RESUME") {
            val wanted = cmd["runId"] as? String
            if (wanted != null && wanted.isNotEmpty() && active != null && active?.id != wanted)
                return "$type refers to a different run than the one in progress"
            val svc = HelperService.instance
            if (type == "PAUSE") {
                if (svc == null || (active == null && !svc.isRunnerBusy())) return "No job is running on this tablet"
                if (svc.isRunnerPaused()) return "The job is already paused"
            }
            if (type == "RESUME" && svc?.isRunnerPaused() != true) return "The job is not paused"
            return null
        }
        if (type == "STATUS" || type == "SYNC") return null

        if (type.startsWith("VERIFY")) {
            if (!Access.can(app, Access.P_REMOTE_JOBS)) return "Remote job execution is disabled by the administrator"
            if (num(cmd["tab"]) !in listOf(1, 2)) return "Invalid tab"
            if (num(cmd["limit"]) !in listOf(0, 5)) return "Invalid limit"
            return null
        }
        // ---- START / DRY_RUN ----
        val dry = type == "DRY_RUN"
        val tab = num(cmd["tab"]) ?: return "Missing tab"
        val term = num(cmd["term"]) ?: return "Missing term"
        val scope = cmd["scope"] as? String ?: return "Missing scope"
        val limit = num(cmd["limit"]) ?: return "Missing limit"
        val onlyFailed = cmd["onlyFailed"] as? Boolean ?: return "Missing onlyFailed"
        val overwrite = cmd["overwrite"] as? Boolean ?: return "Missing overwrite"
        val dryFlag = cmd["dryRun"] as? Boolean ?: return "Missing dryRun"
        if (dryFlag != dry) return "dryRun flag does not match the command type"
        if (!Access.can(app, Access.P_REMOTE_JOBS)) return "Remote job execution is disabled by the administrator"
        if (!dry && !Access.can(app, Access.P_REMOTE_LIVE)) return "Live uploads are disabled by the administrator for this tablet"

        // tab / term / scope must agree exactly; never silently switch term
        when (tab) {
            1 -> if (term != 0 || scope != "") return "Monthly Test must use an empty scope and no term"
            2 -> {
                if (term !in 1..3) return "SBA requires a valid term (1, 2 or Final)"
                if (scope != "sba$term") return "Scope does not match the requested SBA term"
            }
            else -> return "Invalid tab"
        }
        if (limit != 0 && limit != 5) return "Invalid student limit"
        if (dry && (limit != 0 || onlyFailed)) return "Dry Run is always a full-class pass"
        if (overwrite && !dry && cmd["overwriteConfirmed"] != true) return "Overwrite requires explicit confirmation"
        if (!dry) {
            if (cmd["liveConfirmed"] != true) return "Live upload requires explicit confirmation"
            if (!isRemoteLiveEnabled(app))
                return "Remote live uploads are switched OFF on this tablet (turn on \"Remote live uploads\" in the app)"
        }
        if (HelperService.instance == null) return "Accessibility service is not enabled on this tablet"
        if (app.packageManager.getLaunchIntentForPackage("pk.gov.sed.sis") == null) return "The SIS app (pk.gov.sed.sis) is not installed on this tablet"
        if (active != null || HelperService.instance?.isRunnerBusy() == true) return "Another job is already running on this tablet"
        val sba = tab == 2
        if (Store.totalFor(app, sba) <= 0) return "No CSV imported for " + (if (sba) "SBA" else "Monthly Test")
        if (onlyFailed && Store.failCountFor(app, scope) <= 0) return "There are no failed students to retry for " + Store.scopeLabel(scope)
        return null
    }

    // ---- claim: the single point that guarantees "at most once" ----
    private fun claim(id: String, newStatus: String, message: String?, retryExpiry: Boolean = true, cb: (Boolean) -> Unit) {
        val ref = db().collection("sis_commands").document(id)
        db().runTransaction { tx ->
            val snap = tx.get(ref)
            if (snap.getString("status") != "queued") {
                false
            } else {
                val upd = HashMap<String, Any>()
                upd["status"] = newStatus
                upd["updatedAt"] = FieldValue.serverTimestamp()
                if (newStatus == "accepted") upd["acceptedAt"] = FieldValue.serverTimestamp()
                else upd["completedAt"] = FieldValue.serverTimestamp()
                if (message != null) upd["errorMessage"] = message.take(480)
                tx.update(ref, upd)
                true
            }
        }.addOnSuccessListener { ok -> cb(ok == true) }
            .addOnFailureListener { e ->
                val denied = (e as? FirebaseFirestoreException)?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
                if (denied && newStatus == "accepted" && retryExpiry) {
                    // The server refuses to accept an expired command: retire it.
                    claim(id, "expired", "Command expired before the tablet accepted it", false) { cb(false) }
                } else {
                    cb(false)   // stays queued; the next rescan retries until it expires
                }
            }
    }

    private fun finishCommand(id: String, status: String, result: Map<String, Any>?, error: String?) {
        val m = HashMap<String, Any>()
        m["status"] = status
        m["updatedAt"] = FieldValue.serverTimestamp()
        m["completedAt"] = FieldValue.serverTimestamp()
        if (result != null) m["result"] = result
        if (error != null) m["errorMessage"] = error.take(480)
        db().collection("sis_commands").document(id).update(m)
    }

    // =====================================================================================
    // STOP
    // =====================================================================================

    /**
     * Same actions as the tablet's Verification screen. "completed" means the job was started or
     * the action was done; student data and the Excel file stay on the tablet.
     */
    private fun handleVerify(id: String, cmd: Map<String, Any?>, type: String) {
        val sba = num(cmd["tab"])?.toInt() == 2
        val svc = HelperService.instance
        val error: String? = when {
            svc == null -> "Accessibility service is OFF on the tablet"
            svc.isRunnerBusy() -> "A job is already running on this tablet"
            type == "VERIFY" -> {
                val limit = num(cmd["limit"])?.toInt() ?: 0
                if (sba) svc.startSbaVerification(limit) else svc.startVerification(limit)
            }
            type == "VERIFY_EXPORT" -> {
                val saved = if (sba) SbaVerification.export(app) else Verification.export(app, "remote export")
                if (saved) null else "Excel export failed on the tablet"
            }
            else -> { if (sba) SbaVerification.clear(app) else Verification.clear(app); null }
        }
        if (error == null) finishCommand(id, "completed", statusResult(), null)
        else finishCommand(id, "failed", null, error)
    }

    private fun handleStop(id: String, done: () -> Unit) {
        val svc = HelperService.instance
        if (svc == null || !svc.isRunnerBusy()) {
            finishCommand(id, "completed", mapOf("stopped" to false, "note" to "No job was running"), null)
            done()
            return
        }
        svc.requestStop()
        waitUntilIdle(System.currentTimeMillis() + STOP_WAIT_MS) { idle ->
            if (idle) finishCommand(id, "completed", mapOf("stopped" to true), null)
            else {
                recordError("STOP was requested but the runner is still busy")
                finishCommand(id, "failed", null,
                    "Stop was requested but the runner is still busy after 20 s. It stops between steps; check the tablet.")
            }
            done()
        }
    }

    // =====================================================================================
    // PAUSE / RESUME
    // =====================================================================================

    private fun handlePause(id: String, done: () -> Unit) {
        val svc = HelperService.instance
        if (svc == null || !svc.isRunnerBusy()) {
            finishCommand(id, "completed", mapOf("paused" to false, "note" to "No job was running"), null)
            done()
            return
        }
        svc.requestPause()
        done()   // never keep STOP waiting behind a pending pause
        waitForPause(System.currentTimeMillis() + 90_000L) { state ->
            when (state) {
                "paused" -> finishCommand(id, "completed", mapOf("paused" to true), null)
                "ended" -> finishCommand(id, "completed", mapOf("paused" to false, "note" to "The job ended before it could pause"), null)
                else -> finishCommand(id, "failed", null, "Pause was requested but not reached within 90 s")
            }
        }
    }

    private fun waitForPause(deadline: Long, cb: (String) -> Unit) {
        val svc = HelperService.instance
        val state: String? = when {
            svc?.isRunnerPaused() == true -> "paused"
            svc == null || !svc.isRunnerBusy() -> "ended"
            System.currentTimeMillis() >= deadline -> "timeout"
            else -> null
        }
        if (state != null) cb(state) else main.postDelayed({ waitForPause(deadline, cb) }, 500)
    }

    private fun handleResume(id: String, done: () -> Unit) {
        val svc = HelperService.instance
        if (svc == null || !svc.isRunnerPaused()) {
            finishCommand(id, "completed", mapOf("resumed" to false, "note" to "The job was not paused"), null)
        } else {
            svc.requestResume()
            finishCommand(id, "completed", mapOf("resumed" to true), null)
        }
        done()
    }

    private fun waitUntilIdle(deadline: Long, cb: (Boolean) -> Unit) {
        val busy = HelperService.instance?.isRunnerBusy() == true
        when {
            !busy -> cb(true)
            System.currentTimeMillis() >= deadline -> cb(false)
            else -> main.postDelayed({ waitUntilIdle(deadline, cb) }, 500)
        }
    }

    // =====================================================================================
    // START / DRY_RUN
    // =====================================================================================

    private fun launchJob(id: String, cmd: Map<String, Any?>, dry: Boolean, done: () -> Unit) {
        val svc = HelperService.instance
        val tab = num(cmd["tab"]) ?: 1
        val term = num(cmd["term"]) ?: 0
        val limit = num(cmd["limit"]) ?: 0
        val onlyFailed = cmd["onlyFailed"] as? Boolean ?: false
        val overwrite = cmd["overwrite"] as? Boolean ?: false
        // Monthly Test period chosen on the dashboard; saved so the tablet's Settings show it too.
        if (tab == 1) {
            (cmd["testYear"] as? String)?.takeIf { it.isNotBlank() }?.let { Store.setTestYearOverride(app, it) }
            (cmd["testMonth"] as? String)?.takeIf { it.isNotBlank() }?.let { Store.setTestMonthOverride(app, it) }
        }
        lastOutcome = ""
        val label = if (tab == 2) "SBA \u00B7 " + (when (term) { 1 -> "1st Term"; 2 -> "2nd Term"; else -> "Final Term" }) else "Monthly Test"
        val job = Job(id, dry, label)
        if (svc == null) {
            job.failBeforeStart("Accessibility service stopped before the job could start")
            done()
            return
        }
        active = job
        prefs().edit().putString("active_cmd", id).apply()

        val run = HashMap<String, Any>()
        run["commandId"] = id
        run["ownerUid"] = uid
        run["deviceId"] = deviceId
        run["schoolId"] = (cmd["schoolId"] as? String) ?: ""
        run["tab"] = tab
        run["term"] = term
        run["scope"] = (cmd["scope"] as? String) ?: ""
        run["dryRun"] = dry
        run["limit"] = limit
        run["onlyFailed"] = onlyFailed
        run["overwrite"] = overwrite
        run["status"] = "starting"
        run["total"] = 0
        run["processed"] = 0
        run["okCount"] = 0
        run["failCount"] = 0
        run["skipCount"] = 0
        run["progress"] = 0
        run["createdAt"] = FieldValue.serverTimestamp()
        run["updatedAt"] = FieldValue.serverTimestamp()

        // If the network drops between "accepted" and "started", do NOT start the job late.
        var settled = false
        val timeout = Runnable {
            if (!settled) {
                settled = true
                job.failBeforeStart("Network lost while starting; the job was not started")
                done()
            }
        }
        main.postDelayed(timeout, LAUNCH_TIMEOUT_MS)

        val cmdRef = db().collection("sis_commands").document(id)
        db().collection("sis_runs").document(id).set(run)
            .addOnSuccessListener {
                if (settled) return@addOnSuccessListener
                val running = HashMap<String, Any>()
                running["status"] = "running"
                running["updatedAt"] = FieldValue.serverTimestamp()
                running["startedAt"] = FieldValue.serverTimestamp()
                running["runId"] = id
                cmdRef.update(running)
                    .addOnSuccessListener {
                        if (settled) return@addOnSuccessListener
                        settled = true
                        main.removeCallbacks(timeout)
                        val err = svc.remoteStart(dry, limit, onlyFailed, tab, term, overwrite, job)
                        if (err != null) job.failBeforeStart(err)
                        done()
                    }
                    .addOnFailureListener { e ->
                        if (settled) return@addOnFailureListener
                        settled = true
                        main.removeCallbacks(timeout)
                        job.failBeforeStart("Could not mark the command as running: " + (e.message ?: "error"))
                        done()
                    }
            }
            .addOnFailureListener { e ->
                if (settled) return@addOnFailureListener
                settled = true
                main.removeCallbacks(timeout)
                job.failBeforeStart("Could not create the run record: " + (e.message ?: "error"))
                done()
            }
    }

    /** Real progress of the job that the Runner is executing for a remote command. */
    private class Job(val id: String, val dry: Boolean, val label: String) : RunListener {
        @Volatile var finished = false
        private var total = 0
        private var processed = 0
        private var ok = 0
        private var failed = 0
        private var skipped = 0
        private val reasons = LinkedHashMap<String, Int>()
        private val rows = ArrayList<Int>()
        private var lastWrite = 0L
        private var sameCount = 0
        private var curRow = 0
        private var curStage = ""
        private var rowChanged = false
        private var pausedNow = false

        fun snapshot(): Progress = synchronized(this) {
            Progress(label, dry, total, processed, ok, failed, skipped, pausedNow, curStage)
        }

        override fun onStarted(total: Int) {
            synchronized(this) { this.total = total }
            writeRun("running", null, false)
            event("job_started", null, null, "Job started: " + label + (if (dry) " (dry run)" else " (live)"))
        }

        override fun onStage(row: Int, stage: String) {
            val due = synchronized(this) {
                val changed = row != curRow
                curRow = row
                curStage = stage
                if (changed) rowChanged = true
                changed || System.currentTimeMillis() - lastWrite >= STAGE_MIN_MS
            }
            if (due) writeRun(if (pausedNow) "paused" else "running", null, false)
        }

        override fun onPaused() {
            synchronized(this) { pausedNow = true }
            writeRun("paused", null, false)
            event("job_paused", null, null, "Job paused")
        }

        override fun onResumed() {
            synchronized(this) { pausedNow = false }
            writeRun("running", null, false)
            event("job_resumed", null, null, "Job resumed")
        }

        private fun eventTypeFor(code: String): String = when {
            code == "SAME" -> "student_same"
            code == "OK" || code == "DRY_OK" -> "student_ok"
            code.startsWith("SKIP") -> "student_skipped"
            else -> "student_failed"
        }

        private fun eventTextFor(row: Int, code: String): String = "Student #" + row + ": " + when {
            code == "SAME" -> "already entered"
            code == "OK" -> "saved"
            code == "DRY_OK" -> "checked (dry run)"
            code.startsWith("SKIP") -> "skipped"
            else -> "failed"
        }

        /** Activity feed entry. Only a CSV row number and an anonymous code: no student data. */
        private fun event(type: String, row: Int?, code: String?, text: String) {
            val m = HashMap<String, Any>()
            m["type"] = type
            if (row != null) m["row"] = row
            if (code != null) m["code"] = code
            m["text"] = text.take(140)
            m["at"] = FieldValue.serverTimestamp()
            db0().collection("sis_runs").document(id).collection("events").add(m)
        }

        override fun onStudent(row: Int, total: Int, processed: Int, ok: Int, failed: Int, skipped: Int, code: String) {
            val due = synchronized(this) {
                this.total = total; this.processed = processed; this.ok = ok; this.failed = failed; this.skipped = skipped
                if (code == "SAME") sameCount++
                val isFailure = !(code == "OK" || code == "SAME" || code == "DRY_OK" || code.startsWith("SKIP"))
                if (isFailure) {
                    reasons[code] = (reasons[code] ?: 0) + 1
                    if (rows.size < 200) rows.add(row)
                }
                System.currentTimeMillis() - lastWrite >= PROGRESS_MIN_MS || processed >= total
            }
            if (due) writeRun(if (pausedNow) "paused" else "running", null, false)
            event(eventTypeFor(code), row, code, eventTextFor(row, code))
        }

        override fun onFinished(summary: RunSummary) {
            synchronized(this) {
                total = summary.total; processed = summary.processed; ok = summary.ok
                failed = summary.failed; skipped = summary.skipped
                reasons.clear(); reasons.putAll(summary.reasons)
                rows.clear(); rows.addAll(summary.failedRows.take(200))
            }
            finished = true
            val why = summary.interruptReason
            val human = reasonText(why)
            // A person's stop is not an error; a device interruption or a failure is.
            val runError = when (summary.status) { "failed" -> summary.error ?: human; "interrupted" -> human; else -> null }
            writeRun(summary.status, runError, true, why)
            RemoteAgent.lastOutcome = when (summary.status) {
                "completed" -> "Last job completed: ${summary.ok} OK, ${summary.failed} failed, ${summary.skipped} skipped"
                "stopped" -> "Last job stopped (${summary.processed}/${summary.total} done)"
                "interrupted" -> "Last job interrupted: " + (human ?: "")
                else -> "Last job failed: " + (runError ?: "")
            }
            event(
                when (summary.status) { "completed" -> "job_completed"; "stopped" -> "job_stopped"; "interrupted" -> "job_interrupted"; else -> "job_failed" },
                null, why, (runError ?: human ?: (if (summary.status == "completed") "Job completed" else "Job ended")).take(140)
            )
            val cmdStatus = when (summary.status) { "completed" -> "completed"; "stopped" -> "stopped"; else -> "failed" }
            val result = HashMap<String, Any>()
            result["total"] = summary.total
            result["processed"] = summary.processed
            result["ok"] = summary.ok
            result["failed"] = summary.failed
            result["skipped"] = summary.skipped
            result["dryRun"] = dry
            result["runStatus"] = summary.status
            if (why != null) result["interruptReason"] = why
            finishCommand(id, cmdStatus, result, runError ?: human)
            main.post { endJob(runError) }
        }

        /** The job never reached the Runner (or the Runner refused it). */
        fun failBeforeStart(reason: String) {
            finished = true
            RemoteAgent.lastOutcome = "Last job could not start: " + reason
            event("job_failed", null, null, reason)
            writeRun("failed", reason, true)
            finishCommand(id, "failed", null, reason)
            main.post { endJob(reason) }
        }

        /** Keeps "last updated" fresh between students so the dashboard can tell silence from slowness. */
        fun touch() {
            if (finished) return
            val m = HashMap<String, Any>()
            m["updatedAt"] = FieldValue.serverTimestamp()
            db0().collection("sis_runs").document(id).update(m)
        }

        /** SYNC: push the current numbers now. */
        fun flush() { if (!finished) writeRun("running", null, false) }

        private fun db0() = FirebaseFirestore.getInstance()

        private fun writeRun(status: String, error: String?, terminal: Boolean, interruptReason: String? = null) {
            val m = HashMap<String, Any>()
            synchronized(this) {
                lastWrite = System.currentTimeMillis()
                m["status"] = status
                m["total"] = total
                m["processed"] = processed
                m["okCount"] = ok
                m["failCount"] = failed
                m["skipCount"] = skipped
                m["progress"] = if (total > 0) (processed * 100 / total).coerceIn(0, 100) else 0
                m["failReasons"] = HashMap(reasons)
                m["failedRows"] = ArrayList(rows)
                m["sameCount"] = sameCount
                m["currentRow"] = curRow
                m["stage"] = if (terminal) "" else curStage
                if (rowChanged) {
                    m["rowStartedAt"] = FieldValue.serverTimestamp()
                    rowChanged = false
                }
            }
            m["updatedAt"] = FieldValue.serverTimestamp()
            if (terminal) m["finishedAt"] = FieldValue.serverTimestamp()
            if (error != null) m["error"] = error.take(280)
            if (interruptReason != null) m["interruptReason"] = interruptReason
            db0().collection("sis_runs").document(id).update(m)
        }
    }

    /** Plain-language explanation of why a run ended early (shown on the dashboard). */
    private fun reasonText(r: String?): String? = when (r) {
        "remote_stop" -> "Stopped from the dashboard"
        "local_stop" -> "Stopped on the tablet"
        "user_stop" -> "Stopped by the user"
        "device_locked" -> "Interrupted: the administrator locked this device"
        "device_revoked" -> "Interrupted: the administrator revoked this device's access"
        "authorization_expired" -> "Interrupted: authorization could not be verified in time (offline too long)"
        "accessibility_off" -> "Interrupted: the Accessibility service was turned off"
        "screen_locked" -> "Interrupted: the tablet screen was locked or turned off"
        "safety_stop" -> "Safety stop: could not confirm the SIS Search screen"
        "consecutive_failures" -> "Stopped after 3 consecutive student failures"
        "exception" -> "Stopped by an internal error"
        "navigation" -> "Could not open the SIS app and reach Students > Search Students"
        else -> null
    }

    private fun endJob(error: String?) {
        active = null
        prefs().edit().remove("active_cmd").apply()
        if (error != null) recordError(error) else { lastError = ""; lastErrorAt = 0L }
        writeHeartbeat()
    }

    /** After a crash / process kill the previous job cannot still be running: close its records honestly. */
    private fun recoverInterruptedRun() {
        val id = prefs().getString("active_cmd", null) ?: return
        if (active != null || HelperService.instance?.isRunnerBusy() == true) return
        prefs().edit().remove("active_cmd").apply()
        val run = HashMap<String, Any>()
        run["status"] = "interrupted"
        run["updatedAt"] = FieldValue.serverTimestamp()
        run["finishedAt"] = FieldValue.serverTimestamp()
        run["error"] = "The app was restarted while this job was running"
        db().collection("sis_runs").document(id).update(run)
        finishCommand(id, "failed", null, "The app was restarted while this job was running")
        recordError("Previous job was interrupted by an app restart")
    }

    // =====================================================================================
    // heartbeat / status
    // =====================================================================================

    private fun recordError(msg: String) {
        lastError = msg.take(280)
        lastErrorAt = System.currentTimeMillis()
    }

    private fun currentError(): String {
        if (HelperService.instance == null) return "Accessibility service is OFF"
        if (lastError.isNotEmpty() && System.currentTimeMillis() - lastErrorAt > ERROR_TTL_MS) { lastError = ""; lastErrorAt = 0L }
        return lastError
    }

    private fun statusMap(): HashMap<String, Any>? {
        val st = device ?: return null
        if (!st.boundToThisUid) return null
        val svc = HelperService.instance
        val tab = svc?.panelTab() ?: 0
        val term = svc?.panelTerm() ?: 0
        val scope = if (tab == 2) (if (term in 1..3) "sba$term" else "sba0") else ""
        val busy = svc?.isRunnerBusy() == true || active != null
        val lvl = Access.level(app)
        val state = when {
            lvl == Access.Level.LOCKED || lvl == Access.Level.REVOKED || lvl == Access.Level.SUSPENDED -> "locked"
            lvl != Access.Level.ACTIVE -> "pending"
            svc == null -> "error"
            busy -> "busy"
            else -> "idle"
        }
        val m = HashMap<String, Any>()
        m["ownerUid"] = uid
        m["deviceId"] = deviceId
        m["lastHeartbeat"] = FieldValue.serverTimestamp()
        m["appVersion"] = DeviceLicense.appVersion(app)
        m["androidVersion"] = Build.VERSION.RELEASE ?: ""
        m["model"] = Build.MODEL ?: "Android"
        m["state"] = state
        m["accessibilityEnabled"] = svc != null
        m["remoteLiveEnabled"] = isRemoteLiveEnabled(app)
        m["runnerBusy"] = busy
        m["tab"] = tab
        m["term"] = term
        m["scope"] = scope
        m["currentRunId"] = active?.id ?: ""
        m["currentCommandId"] = active?.id ?: ""
        m["lastError"] = currentError()
        m["csvMonthlyCount"] = Store.totalFor(app, false)
        m["csvSbaCount"] = Store.totalFor(app, true)
        m["okCount"] = Store.okCountFor(app, scope)
        m["failCount"] = Store.failCountFor(app, scope)
        m["authState"] = lvl.name.lowercase()
        m["ackSeq"] = Access.authSeq(app).toInt()
        return m
    }

    private fun statusResult(): Map<String, Any> {
        val m = statusMap() ?: return mapOf("state" to "pending")
        val r = HashMap<String, Any>()
        for (k in listOf("state", "accessibilityEnabled", "remoteLiveEnabled", "runnerBusy", "tab", "term", "scope",
            "csvMonthlyCount", "csvSbaCount", "okCount", "failCount", "appVersion")) {
            m[k]?.let { r[k] = it }
        }
        return r
    }

    /** At most one heartbeat write is outstanding, so a long offline period cannot queue a flood. */
    private fun writeHeartbeat(force: Boolean = false, cb: ((Boolean) -> Unit)? = null) {
        val m = statusMap()
        if (m == null) { cb?.invoke(false); return }
        val now = System.currentTimeMillis()
        if (!force && hbPending && now - hbPendingSince < 5 * 60_000L) { cb?.invoke(false); return }
        hbPending = true
        hbPendingSince = now
        db().collection("sis_device_status").document(deviceId).set(m)
            .addOnSuccessListener { hbPending = false; lastHbOkAt = System.currentTimeMillis(); cb?.invoke(true) }
            .addOnFailureListener { e ->
                hbPending = false
                recordError("Status write failed: " + ((e as? FirebaseFirestoreException)?.code?.name ?: (e.message ?: "error")))
                cb?.invoke(false)
            }
    }
}
