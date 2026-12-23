package com.gshabbir.sisassistant

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Device identity, registration and approval gate.
 *
 * The Android ID is only a *label*. Trust comes from the Firebase Authentication UID: the tablet
 * signs in anonymously and its record `sis_devices/{androidId}` stores `ownerUid`. Firestore rules
 * accept commands and heartbeats only from that UID, and only an administrator can bind or
 * re-bind a UID (the tablet can merely ask by writing `pendingUid`).
 */
object DeviceLicense {
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var lastStep = ""

    data class Result(val allowed: Boolean, val message: String, val deviceId: String)

    /** Snapshot of this tablet's server-side record. */
    data class DeviceState(
        val deviceId: String,
        val uid: String,
        val boundToThisUid: Boolean,   // ownerUid == our auth UID
        val pendingBind: Boolean,      // we asked the admin to (re)bind us
        val allowed: Boolean,
        val status: String,            // pending | active | locked
        val schoolId: String,
        val expired: Boolean,
        val message: String
    ) {
        /** Approved, unlocked, unexpired AND bound to this very UID. */
        val approved: Boolean get() = boundToThisUid && allowed && status == "active" && !expired
    }

    fun deviceId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: ""

    fun appVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (_: Exception) { "?" }

    // ---- small blocking helpers (always called from a worker thread) ----
    private fun <T> await(t: Task<T>, seconds: Long = 20): T = try {
        Tasks.await(t, seconds, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
        throw (e.cause as? Exception) ?: e
    }

    private fun isDenied(e: Exception): Boolean =
        (e as? FirebaseFirestoreException)?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED

    /** Signs in anonymously (once; the session survives restarts) and returns the UID. */
    fun ensureAuth(): String {
        val auth = FirebaseAuth.getInstance()
        lastStep = "sign-in"
        auth.currentUser?.let { return it.uid }
        val user = await(auth.signInAnonymously()).user
            ?: throw IllegalStateException("Anonymous sign-in returned no user")
        return user.uid
    }

    /** Which Firebase project this APK was built for (from google-services.json). */
    private fun projectTag(): String = try {
        " [Firebase project: " + FirebaseApp.getInstance().options.projectId + "]"
    } catch (_: Exception) { "" }

    private fun friendly(e: Exception): String {
        val m = e.message ?: e.javaClass.simpleName
        return friendlyBase(e, m) + projectTag() + (if (lastStep.isNotEmpty()) " [step: $lastStep]" else "")
    }

    private fun friendlyBase(e: Exception, m: String): String {
        return when {
            m.contains("ADMIN_ONLY_OPERATION", true) || m.contains("OPERATION_NOT_ALLOWED", true) ->
                "Anonymous sign-in is disabled in Firebase Authentication. Ask the administrator to enable it."
            isDenied(e) -> "The server refused this request (permission denied)."
            else -> "Server verification failed: $m"
        }
    }

    fun describeError(e: Exception): String = friendly(e)

    private fun readDevice(ref: DocumentReference): DocumentSnapshot? =
        try { lastStep = "read sis_devices"; await(ref.get()) } catch (e: Exception) { if (isDenied(e)) null else throw e }

    /**
     * Creates the pending record on first run, or asks for a re-bind when the record belongs to
     * another UID (reinstall, cleared app data, or a record created before secure binding).
     * Throws on network / auth errors.
     */
    fun register(context: Context): DeviceState {
        val id = deviceId(context)
        if (id.isBlank()) throw IllegalStateException("Could not identify this tablet.")
        val uid = ensureAuth()
        val db = FirebaseFirestore.getInstance()
        val ref = db.collection("sis_devices").document(id)
        val model = Build.MODEL ?: "Android tablet"
        val androidVersion = Build.VERSION.RELEASE ?: ""
        val appVersion = appVersion(context)

        var snap = readDevice(ref)
        // Legacy open rules may allow reading a record owned by another UID.
        // Request a bind even when that read succeeds.
        if (snap != null && snap.exists()) {
            val owner = snap.getString("ownerUid") ?: ""
            val pending = snap.getString("pendingUid") ?: ""
            if (owner != uid && pending != uid) {
                lastStep = "claim pendingUid"; await(ref.update("pendingUid", uid))
                snap = readDevice(ref)
            }
        }
        if (snap == null) {
            // Record exists but is not ours: ask the administrator to bind this UID.
            try { lastStep = "claim pendingUid"; await(ref.update("pendingUid", uid)) } catch (e: Exception) { if (!isDenied(e)) throw e }
            snap = readDevice(ref)
        } else if (!snap.exists()) {
            val data = hashMapOf<String, Any>(
                "deviceId" to id,
                "model" to model,
                "androidVersion" to androidVersion,
                "appVersion" to appVersion,
                "status" to "pending",
                "allowed" to false,
                "ownerUid" to uid,
                "registeredAt" to FieldValue.serverTimestamp()
            )
            lastStep = "create device record"
            try { await(ref.set(data)) } catch (e: Exception) { if (!isDenied(e)) throw e }
            snap = readDevice(ref)
        }
        if (snap == null || !snap.exists()) {
            return DeviceState(id, uid, false, false, false, "pending", "", false,
                "The server did not accept this tablet's registration. Send the Device ID to the administrator.")
        }
        return stateFrom(id, uid, snap)
    }

    /** Pure mapping of a device document to [DeviceState]; also used by the live listener. */
    fun stateFrom(id: String, uid: String, snap: DocumentSnapshot): DeviceState {
        val owner = snap.getString("ownerUid") ?: ""
        val pending = snap.getString("pendingUid") ?: ""
        val bound = owner == uid
        val allowed = snap.getBoolean("allowed") == true
        val status = snap.getString("status") ?: "pending"
        val school = snap.getString("schoolId") ?: ""
        val expired = try {
            val ex = snap.getTimestamp("expiry")
            ex != null && Timestamp.now().seconds > ex.seconds
        } catch (_: Exception) { snap.contains("expiry") } // unreadable expiry -> treat as expired (fail closed)
        val msg = when {
            !bound && pending == uid ->
                "This tablet is waiting for the administrator to bind it to this installation."
            !bound ->
                "This tablet is not bound to this installation. Ask the administrator to bind it."
            expired -> "License expired."
            status == "locked" -> "This tablet is locked by the administrator."
            allowed && status == "active" -> "Approved"
            else -> "This tablet is awaiting administrator approval."
        }
        return DeviceState(id, uid, bound, !bound && pending == uid, allowed, status, school, expired, msg)
    }

    /** Best effort: keep descriptive fields fresh. The rules allow only these three fields. */
    fun refreshDescriptiveFields(context: Context, state: DeviceState) {
        if (!state.boundToThisUid) return
        try {
            val ref = FirebaseFirestore.getInstance().collection("sis_devices").document(state.deviceId)
            await(ref.update(mapOf(
                "model" to (Build.MODEL ?: "Android tablet"),
                "androidVersion" to (Build.VERSION.RELEASE ?: ""),
                "appVersion" to appVersion(context)
            )))
        } catch (_: Exception) { }
    }

    /** Gate used by MainActivity (unchanged contract). */
    fun check(context: Context): Result {
        val id = deviceId(context)
        if (id.isBlank()) return Result(false, "Could not identify this tablet.", id)
        return try {
            ensureAuth()
            val db = FirebaseFirestore.getInstance()
            lastStep = "read sis_config"
            val cfg = await(db.collection("sis_config").document("app").get())
            if (!cfg.exists()) return Result(false, "Configuration: sis_config/app is missing.", id)
            val required = cfg.getBoolean("licenseRequired") ?: true
            Access.setLicenseRequired(context, required)
            val state = register(context)
            refreshDescriptiveFields(context, state)
            if (!required) return Result(true, "Licensing is not enabled yet.", id)
            if (state.approved) Result(true, "Approved", id) else Result(false, state.message, id)
        } catch (e: Exception) {
            Result(false, friendly(e), id)
        }
    }

    fun checkAsync(context: Context, callback: (Result) -> Unit) {
        val app = context.applicationContext
        io.execute { val r = check(app); (context as? android.app.Activity)?.runOnUiThread { callback(r) } }
    }
}
