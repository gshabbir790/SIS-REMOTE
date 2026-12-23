package com.gshabbir.sisassistant

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The single source of truth for "is this tablet allowed to do X right now?".
 *
 * The administrator decides (device document: status + perms + leaseHours). The tablet only mirrors that
 * decision. Every protected action (job start, CSV import, report export, reset, floating panel, remote
 * commands) asks this object, so hiding a button is never the only protection.
 *
 * Rules
 *  - Fail closed: a tablet that has never been verified by the server is restricted.
 *  - A cached ACTIVE never grants access forever: it is only valid for a lease (default 24 h) after the last
 *    server-confirmed snapshot. After that the tablet is SUSPENDED until it verifies again.
 *  - Restrictions (locked / revoked / deleted) apply immediately, even from the offline cache.
 *    Grants (active, permissions) are only taken from a server-confirmed snapshot.
 *  - The state survives app restarts and reboots (SharedPreferences), so a locked tablet stays locked.
 *
 * An offline tablet cannot receive an immediate remote lock: it is locked as soon as it reconnects, or when
 * its lease expires, whichever happens first.
 */
object Access {
    const val P_REMOTE_LIVE = "remoteLive"
    const val P_LOCAL_PANEL = "localPanel"
    const val P_LOCAL_UPLOAD = "localUpload"
    const val P_IMPORT_MONTHLY = "importMonthly"
    const val P_IMPORT_SBA = "importSba"
    const val P_SAVE_REPORT = "saveReport"
    const val P_RESET = "resetProgress"
    const val P_FLOAT = "floatingPanel"
    const val P_REMOTE_JOBS = "remoteJobs"
    const val P_SCREEN = "screenPreview"

    // Only these two features are controlled by the administrator.
    val ALL = listOf(P_LOCAL_UPLOAD, P_LOCAL_PANEL)
    private fun defaultAllowed(perm: String) = perm != P_LOCAL_UPLOAD && perm != P_LOCAL_PANEL


    enum class Level { ACTIVE, PENDING, LOCKED, REVOKED, SUSPENDED, UNKNOWN }

    private const val PREFS = "access"
    private const val DEFAULT_LEASE_HOURS = 24
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var lastNotified: Level? = null

    private fun p(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun addListener(l: () -> Unit) { listeners.addIfAbsent(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyAccessChanged() { for (l in listeners) { try { l() } catch (_: Exception) { } } }

    // ------------------------------------------------------------------ state
    /** Legacy open mode: the administrator switched "Require device approval" OFF and nothing restricts this tablet. */
    private fun openMode(c: Context, stored: String): Boolean =
        !p(c).getBoolean("license_required", true) && (stored == "pending" || stored == "unknown")

    private fun leaseOk(c: Context): Boolean {
        val v = p(c).getLong("verified_at", 0L)
        if (v <= 0L) return false
        val now = System.currentTimeMillis()
        val leaseMs = p(c).getInt("lease_hours", DEFAULT_LEASE_HOURS).coerceIn(1, 168) * 3_600_000L
        // A clock moved backwards cannot extend the lease.
        return now >= v - 120_000L && now - v <= leaseMs
    }

    fun level(c: Context): Level {
        val stored = p(c).getString("level", "unknown") ?: "unknown"
        if (openMode(c, stored)) return Level.ACTIVE
        return when (stored) {
            "locked" -> Level.LOCKED
            "revoked" -> Level.REVOKED
            "active" -> if (leaseOk(c)) Level.ACTIVE else Level.SUSPENDED
            "pending" -> Level.PENDING
            else -> Level.UNKNOWN
        }
    }

    fun isActive(c: Context): Boolean = level(c) == Level.ACTIVE

    /** True when the tablet is authorized AND the administrator granted this feature. */
    fun can(c: Context, perm: String): Boolean {
        val stored = p(c).getString("level", "unknown") ?: "unknown"
        if (openMode(c, stored)) return true
        return level(c) == Level.ACTIVE && (defaultAllowed(perm) || p(c).getBoolean("p_$perm", false))
    }

    /** Administrator's raw setting for display (independent of the current level). */
    fun granted(c: Context, perm: String): Boolean = defaultAllowed(perm) || p(c).getBoolean("p_$perm", false)

    fun permissionsSet(c: Context): Boolean = p(c).getBoolean("perms_set", false)
    fun lastSyncMs(c: Context): Long = p(c).getLong("verified_at", 0L)
    fun authSeq(c: Context): Long = p(c).getLong("auth_seq", 0L)
    fun leaseHours(c: Context): Int = p(c).getInt("lease_hours", DEFAULT_LEASE_HOURS)

    fun setLicenseRequired(c: Context, required: Boolean) {
        if (p(c).getBoolean("license_required", true) == required) return
        p(c).edit().putBoolean("license_required", required).apply()
        notifyAccessChanged()
    }

    // ------------------------------------------------------------------ updates from the server
    /**
     * Applies the administrator's decision. Returns true when the effective access changed.
     * [fromCache] snapshots may only restrict, never grant.
     */
    fun onServerState(
        c: Context, status: String, allowed: Boolean, bound: Boolean, perms: Map<String, Boolean>,
        leaseHours: Int, authSeq: Long, fromCache: Boolean, deleted: Boolean
    ): Boolean {
        val newLevel = when {
            deleted -> "revoked"
            !bound -> "pending"
            status == "locked" -> "locked"
            status == "revoked" -> "revoked"
            allowed && status == "active" -> "active"
            else -> "pending"
        }
        val before = level(c)
        val sp = p(c)
        val oldPerms = ALL.map { sp.getBoolean("p_$it", false) }
        val ed = sp.edit()
        if (fromCache) {
            if (newLevel != "active") ed.putString("level", newLevel)   // restrictions only
        } else {
            ed.putString("level", newLevel)
            ed.putLong("verified_at", System.currentTimeMillis())
            ed.putInt("lease_hours", leaseHours.coerceIn(1, 168))
            ed.putLong("auth_seq", authSeq)
            ed.putBoolean("perms_set", perms.isNotEmpty())
            for (k in ALL) ed.putBoolean("p_$k", perms[k] == true)
        }
        ed.apply()
        val after = level(c)
        val permsChanged = ALL.map { sp.getBoolean("p_$it", false) } != oldPerms
        if (before != after) lastNotified = after
        if (before != after || permsChanged) notifyAccessChanged()
        return before != after
    }

    /** Re-evaluates time-based rules (lease expiry). Call periodically. */
    fun evaluate(c: Context) {
        val now = level(c)
        if (lastNotified != now) {
            lastNotified = now
            notifyAccessChanged()
        }
    }

    // ------------------------------------------------------------------ messages / reasons
    fun title(l: Level): String = when (l) {
        Level.LOCKED -> "Device Access Locked"
        Level.REVOKED -> "Access Revoked"
        Level.PENDING -> "Waiting for Administrator Approval"
        Level.SUSPENDED -> "Authorization Needs Verification"
        Level.UNKNOWN -> "Checking Authorization"
        Level.ACTIVE -> "Active"
    }

    fun message(l: Level): String = when (l) {
        Level.LOCKED -> "This device has been locked by the administrator.\nPlease contact your administrator to restore access."
        Level.REVOKED -> "The administrator has revoked this device's access.\nExplicit administrator approval is required before it can be used again."
        Level.PENDING -> "This tablet is waiting for the administrator to approve it.\nNo processing or data import is possible until it is approved."
        Level.SUSPENDED -> "This tablet could not confirm its authorization within the permitted offline period.\nConnect to the internet and tap Check Access Status."
        Level.UNKNOWN -> "SIS Assistant is confirming this tablet's authorization with the server.\nConnect to the internet and tap Check Access Status."
        Level.ACTIVE -> ""
    }

    fun statusWord(l: Level): String = when (l) {
        Level.ACTIVE -> "Active"
        Level.LOCKED -> "Locked"
        Level.REVOKED -> "Revoked"
        Level.PENDING -> "Pending approval"
        Level.SUSPENDED -> "Verification required"
        Level.UNKNOWN -> "Unverified"
    }

    /** Reason a running job must stop right now, or null when it may continue. */
    fun stopReasonIfBlocked(c: Context): String? = when (level(c)) {
        Level.ACTIVE -> null
        Level.REVOKED -> "device_revoked"
        Level.SUSPENDED -> "authorization_expired"
        else -> "device_locked"
    }

    /** Why a new job may not start, or null when it may. [remote] = started by an administrator command. */
    fun denyReason(c: Context, remote: Boolean): String? {
        val l = level(c)
        if (l != Level.ACTIVE) return "This tablet is not authorized: " + statusWord(l)
        if (remote && !can(c, P_REMOTE_JOBS)) return "Remote job execution is disabled by the administrator"
        if (!remote && !can(c, P_LOCAL_PANEL)) return "Local control is disabled by the administrator"
        return null
    }
}
