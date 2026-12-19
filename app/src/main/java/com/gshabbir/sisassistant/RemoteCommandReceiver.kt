package com.gshabbir.sisassistant

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import java.util.concurrent.ConcurrentHashMap

object RemoteCommandReceiver {
    private const val TAG = "RemoteCmd"
    private const val HEARTBEAT_MS = 30_000L
    private const val PROGRESS_THROTTLE_MS = 2_000L

    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var listener: ListenerRegistration? = null
    private var heartbeatRunnable: Runnable? = null
    private var appContext: Context? = null
    private var boundService: HelperService? = null

    private val processedCommands = ConcurrentHashMap<String, Long>()
    private var lastProgressWriteAt = 0L

    @Volatile var currentJobId: String = ""
        private set
    @Volatile var currentTab: Int = 0
        private set
    @Volatile var currentTerm: Int = 0
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var assignedSchoolId: String = ""
        private set
    @Volatile var schoolActive: Boolean = false
        private set
    @Volatile var deviceApproved: Boolean = false
        private set
    @Volatile var deviceLocked: Boolean = false
        private set

    fun attach(service: HelperService) {
        boundService = service
        appContext = service.applicationContext
        ensureAuthAndStart()
        startHeartbeat()
    }

    fun detach() {
        listener?.remove()
        listener = null
        heartbeatRunnable?.let { mainHandler.removeCallbacks(it) }
        heartbeatRunnable = null
        boundService = null
    }

    private fun ensureAuthAndStart() {
        val user = auth.currentUser
        if (user == null) {
            auth.signInAnonymously()
                .addOnSuccessListener { startListener() }
                .addOnFailureListener { e ->
                    lastError = "Auth failed: ${e.message ?: "unknown"}"
                    appContext?.let { Store.log(it, "$TAG ${lastError}") }
                }
        } else {
            startListener()
        }
    }

    private fun startListener() {
        val ctx = appContext ?: return
        val uid = auth.currentUser?.uid ?: return
        val devId = DeviceLicense.deviceId(ctx)
        if (devId.isBlank()) return

        // Bind UID to device record (allowed only on permitted telemetry fields by rules)
        db.collection("sis_devices").document(devId)
            .set(
                mapOf(
                    "deviceId" to devId,
                    "authUid" to uid,
                    "model" to (Build.MODEL ?: "Android"),
                    "appVersion" to "0.1",
                    "accessibilityEnabled" to true,
                    "online" to true,
                    "lastSeen" to Timestamp.now()
                ),
                SetOptions.merge()
            )

        listener?.remove()
        listener = db.collection("sis_commands")
            .whereEqualTo("deviceId", devId)
            .whereEqualTo("status", "queued")
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    lastError = "Listener error: ${err.message ?: "disconnected"}"
                    Store.log(ctx, "$TAG ${lastError}")
                    return@addSnapshotListener
                }
                val changes = snap?.documentChanges ?: return@addSnapshotListener
                for (dc in changes) {
                    if (dc.type == DocumentChange.Type.ADDED || dc.type == DocumentChange.Type.MODIFIED) {
                        handleCommandDoc(ctx, dc.document.id, dc.document.data ?: continue)
                    }
                }
            }
    }

    private fun startHeartbeat() {
        heartbeatRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                pushHeartbeat(online = true)
                mainHandler.postDelayed(this, HEARTBEAT_MS)
            }
        }
        heartbeatRunnable = r
        mainHandler.postDelayed(r, 2_000L)
    }

    fun pushHeartbeat(online: Boolean) {
        val ctx = appContext ?: return
        val devId = DeviceLicense.deviceId(ctx)
        if (devId.isBlank()) return
        val svc = boundService
        val runner = svc?.currentRunner
        val state = when {
            !online -> "offline"
            deviceLocked -> "locked"
            !deviceApproved -> "pending_approval"
            runner?.running == true -> "busy"
            svc != null -> "idle"
            else -> "error"
        }
        val payload = hashMapOf<String, Any>(
            "deviceId" to devId,
            "model" to (Build.MODEL ?: "Android"),
            "appVersion" to "0.1",
            "online" to online,
            "state" to state,
            "accessibilityEnabled" to (svc != null),
            "currentJobId" to currentJobId,
            "currentTab" to currentTab,
            "currentTerm" to currentTerm,
            "lastError" to lastError,
            "lastSeen" to Timestamp.now()
        )
        auth.currentUser?.uid?.let { payload["authUid"] = it }
        db.collection("sis_devices").document(devId)
            .set(payload, SetOptions.merge())
    }

    private fun handleCommandDoc(ctx: Context, docId: String, data: Map<String, Any>) {
        val nowMs = System.currentTimeMillis()
        // Prune old entries
        processedCommands.entries.removeIf { nowMs - it.value > 3_600_000L }
        if (processedCommands.putIfAbsent(docId, nowMs) != null) return

        val cmdRef = db.collection("sis_commands").document(docId)
        val cmdType = (data["commandType"] as? String)?.uppercase().orEmpty()
        val devId = DeviceLicense.deviceId(ctx)
        val targetDev = data["deviceId"] as? String ?: ""
        val expiresAt = data["expiresAt"] as? Timestamp

        if (targetDev != devId) {
            reject(cmdRef, "Device mismatch")
            return
        }
        if (expiresAt != null && expiresAt.toDate().time < nowMs) {
            cmdRef.update(
                mapOf(
                    "status" to "expired",
                    "updatedAt" to Timestamp.now(),
                    "errorMessage" to "Command expired before execution"
                )
            )
            return
        }

        val svc = boundService
        if (svc == null && cmdType != "STATUS") {
            reject(cmdRef, "Accessibility Service is not active")
            return
        }

        // Refresh device & school policy before executing
        db.collection("sis_devices").document(devId).get()
            .addOnSuccessListener { devSnap ->
                val allowed = devSnap.getBoolean("allowed") == true
                val status = devSnap.getString("status") ?: "pending"
                val schoolId = devSnap.getString("schoolId") ?: ""
                deviceApproved = allowed && status == "active"
                deviceLocked = status == "locked"
                assignedSchoolId = schoolId

                if (cmdType == "STOP") {
                    cmdRef.update(mapOf("status" to "accepted", "updatedAt" to Timestamp.now()))
                    svc?.currentRunner?.stop()
                    if (currentJobId.isNotEmpty()) {
                        updateRun(currentJobId, mapOf("status" to "stopped", "completedAt" to Timestamp.now()))
                    }
                    cmdRef.update(mapOf("status" to "completed", "completedAt" to Timestamp.now(), "result" to "STOP requested"))
                    pushHeartbeat(true)
                    return@addOnSuccessListener
                }

                if (cmdType == "STATUS" || cmdType == "SYNC") {
                    cmdRef.update(mapOf("status" to "running", "startedAt" to Timestamp.now(), "updatedAt" to Timestamp.now()))
                    pushHeartbeat(true)
                    cmdRef.update(mapOf("status" to "completed", "completedAt" to Timestamp.now(), "result" to "$cmdType synced"))
                    return@addOnSuccessListener
                }

                if (!deviceApproved || deviceLocked) {
                    reject(cmdRef, "Device is not approved or is locked")
                    return@addOnSuccessListener
                }

                val cmdSchoolId = data["schoolId"] as? String ?: ""
                if (cmdSchoolId.isBlank() || cmdSchoolId != schoolId) {
                    reject(cmdRef, "School assignment mismatch")
                    return@addOnSuccessListener
                }

                db.collection("sis_schools").document(schoolId).get()
                    .addOnSuccessListener { schSnap ->
                        schoolActive = schSnap.exists() && (schSnap.getBoolean("active") != false)
                        if (!schoolActive) {
                            reject(cmdRef, "Assigned school is inactive or missing")
                            return@addOnSuccessListener
                        }
                        executeAutomationCommand(ctx, cmdRef, docId, schoolId, data)
                    }
                    .addOnFailureListener { e -> reject(cmdRef, "School check failed: ${e.message}") }
            }
            .addOnFailureListener { e -> reject(cmdRef, "Device check failed: ${e.message}") }
    }

    private fun executeAutomationCommand(
        ctx: Context,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        cmdId: String,
        schoolId: String,
        data: Map<String, Any>
    ) {
        val svc = boundService ?: run { reject(cmdRef, "Accessibility Service unavailable"); return }
        val runner = svc.currentRunner ?: run { reject(cmdRef, "Runner unavailable"); return }
        if (runner.running) {
            reject(cmdRef, "Another automation job is already running")
            return
        }

        val cmdType = (data["commandType"] as? String)?.uppercase().orEmpty()
        val dryRun = cmdType == "DRY_RUN" || (data["dryRun"] as? Boolean == true)
        val scope = (data["scope"] as? String).orEmpty()
        val term = ((data["term"] as? Number)?.toInt() ?: 0)
        val limit = ((data["limit"] as? Number)?.toInt() ?: 0)
        val onlyFailed = data["onlyFailed"] as? Boolean == true
        val overwrite = data["overwrite"] as? Boolean == true

        val tab = when (scope) {
            "" -> 1
            "sba1", "sba2", "sba3" -> 2
            else -> { reject(cmdRef, "Invalid scope: $scope"); return }
        }
        val expectedTerm = when (scope) {
            "sba1" -> 1
            "sba2" -> 2
            "sba3" -> 3
            else -> 0
        }
        if (tab == 2 && term != expectedTerm) {
            reject(cmdRef, "SBA scope '$scope' requires matching term $expectedTerm")
            return
        }

        // Validate CSV presence & student count
        val prevScope = Store.scope
        Store.scope = if (tab == 2) "sba$term" else ""
        val students = Store.load(ctx)
        if (students.isEmpty()) {
            Store.scope = prevScope
            reject(cmdRef, "No CSV students imported for scope '$scope'")
            return
        }

        val jobId = (data["jobId"] as? String)?.ifBlank { cmdId } ?: cmdId
        currentJobId = jobId
        currentTab = tab
        currentTerm = term

        val devId = DeviceLicense.deviceId(ctx)
        val runDoc = hashMapOf<String, Any>(
            "jobId" to jobId,
            "commandId" to cmdId,
            "deviceId" to devId,
            "schoolId" to schoolId,
            "commandType" to cmdType,
            "dryRun" to dryRun,
            "scope" to scope,
            "term" to term,
            "overwrite" to overwrite,
            "status" to "running",
            "totalStudents" to students.size,
            "processed" to 0,
            "successful" to 0,
            "failed" to 0,
            "pending" to students.size,
            "startedAt" to Timestamp.now(),
            "updatedAt" to Timestamp.now()
        )
        db.collection("sis_runs").document(jobId).set(runDoc, SetOptions.merge())
        cmdRef.update(mapOf("status" to "running", "startedAt" to Timestamp.now(), "updatedAt" to Timestamp.now()))
        pushHeartbeat(true)

        mainHandler.post {
            runner.start(dryRun, limit, onlyFailed, tab, term, overwrite)
            monitorRun(ctx, jobId, cmdRef, students.size, dryRun)
        }
    }

    private fun monitorRun(
        ctx: Context,
        jobId: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        total: Int,
        dryRun: Boolean
    ) {
        val poll = object : Runnable {
            override fun run() {
                val runner = boundService?.currentRunner
                val counts = Report.counts(ctx)
                val ok = Store.okCount(ctx)
                val fail = counts.failed
                val processed = (ok + fail).coerceAtMost(total)
                val pending = (total - processed).coerceAtLeast(0)

                val now = System.currentTimeMillis()
                val stillRunning = runner?.running == true
                if (now - lastProgressWriteAt >= PROGRESS_THROTTLE_MS || !stillRunning) {
                    lastProgressWriteAt = now
                    val finalStatus = when {
                        stillRunning -> "running"
                        runner?.stopFlag == true -> "stopped"
                        fail > 0 && ok == 0 -> "failed"
                        else -> "completed"
                    }
                    val patch = hashMapOf<String, Any>(
                        "status" to finalStatus,
                        "totalStudents" to total,
                        "processed" to processed,
                        "successful" to ok,
                        "failed" to fail,
                        "pending" to pending,
                        "dryRun" to dryRun,
                        "updatedAt" to Timestamp.now()
                    )
                    if (!stillRunning) patch["completedAt"] = Timestamp.now()
                    updateRun(jobId, patch)

                    if (!stillRunning) {
                        val cmdStatus = if (finalStatus == "stopped") "stopped" else if (finalStatus == "failed") "failed" else "completed"
                        cmdRef.update(
                            mapOf(
                                "status" to cmdStatus,
                                "completedAt" to Timestamp.now(),
                                "result" to "OK=$ok FAIL=$fail TOTAL=$total"
                            )
                        )
                        currentJobId = ""
                        pushHeartbeat(true)
                        return
                    }
                }
                mainHandler.postDelayed(this, 1_500L)
            }
        }
        mainHandler.postDelayed(poll, 1_500L)
    }

    private fun updateRun(jobId: String, patch: Map<String, Any>) {
        db.collection("sis_runs").document(jobId).set(patch, SetOptions.merge())
    }

    private fun reject(cmdRef: com.google.firebase.firestore.DocumentReference, reason: String) {
        lastError = reason
        cmdRef.update(
            mapOf(
                "status" to "rejected",
                "errorMessage" to reason,
                "completedAt" to Timestamp.now(),
                "updatedAt" to Timestamp.now()
            )
        )
    }
}
