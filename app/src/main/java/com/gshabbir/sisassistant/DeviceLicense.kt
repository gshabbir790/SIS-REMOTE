package com.gshabbir.sisassistant

import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

object DeviceLicense {
    private const val PROJECT = "gps-camera-9af65"
    private const val API_KEY = "AIzaSyALtNdUPsCIQ5jK84C0JLp_r0hJHgLMVMQ"
    private const val BASE = "https://firestore.googleapis.com/v1/projects/$PROJECT/databases/(default)/documents"
    private val io = Executors.newSingleThreadExecutor()
    data class Result(val allowed: Boolean, val message: String, val deviceId: String)

    fun deviceId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: ""

    private fun request(method: String, path: String, body: JSONObject? = null): Pair<Int,String> {
        val separator = if (path.contains("?")) "&" else "?"
        val c = URL("$BASE$path${separator}key=$API_KEY").openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 10000
            c.readTimeout = 10000
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return code to text
        } finally { c.disconnect() }
    }
    private fun s(v: String) = JSONObject().put("stringValue", v)
    private fun b(v: Boolean) = JSONObject().put("booleanValue", v)
    private fun errorText(stage: String, response: Pair<Int,String>): String {
        val detail = try { JSONObject(response.second).optJSONObject("error")?.optString("status", "") ?: "" } catch (_: Exception) { "" }
        return "$stage: HTTP ${response.first}" + if (detail.isNotEmpty()) " ($detail)" else ""
    }
    fun check(context: Context): Result {
        val id = deviceId(context)
        if (id.isBlank()) return Result(false, "Could not identify this tablet.", id)
        return try {
            val cfg = request("GET", "/sis_config/app")
            if (cfg.first != 200) return Result(false, errorText("Configuration", cfg), id)
            val required = JSONObject(cfg.second).optJSONObject("fields")?.optJSONObject("licenseRequired")?.optBoolean("booleanValue", true) ?: true
            if (!required) return Result(true, "Licensing is not enabled yet.", id)
            val path = "/sis_devices/$id"
            var resp = request("GET", path)
            if (resp.first == 404) {
                val fields = JSONObject()
                    .put("deviceId", s(id))
                    .put("model", s(android.os.Build.MODEL ?: "Android tablet"))
                    .put("androidVersion", s(android.os.Build.VERSION.RELEASE ?: ""))
                    .put("appVersion", s("0.1"))
                    .put("status", s("pending"))
                    .put("allowed", b(false))
                val created = request("POST", "/sis_devices?documentId=$id", JSONObject().put("fields", fields))
                if (created.first !in 200..299 && created.first != 409) return Result(false, errorText("Registration", created), id)
                resp = request("GET", path)
            }
            if (resp.first != 200) return Result(false, errorText("Device lookup", resp), id)
            val fields = JSONObject(resp.second).optJSONObject("fields") ?: JSONObject()
            val allowed = fields.optJSONObject("allowed")?.optBoolean("booleanValue", false) ?: false
            val status = fields.optJSONObject("status")?.optString("stringValue", "pending") ?: "pending"
            // Best-effort heartbeat; do not let telemetry failure override approval.
            try {
                val patch = JSONObject().put("fields", JSONObject()
                    .put("lastSeen", JSONObject().put("timestampValue", java.time.Instant.now().toString()))
                    .put("model", s(android.os.Build.MODEL ?: "Android tablet"))
                    .put("appVersion", s("0.1")))
                request("PATCH", path + "?updateMask.fieldPaths=lastSeen&updateMask.fieldPaths=model&updateMask.fieldPaths=appVersion", patch)
            } catch (_: Exception) { }
            val expiry = fields.optJSONObject("expiry")?.optString("timestampValue")
            val expired = try { expiry != null && java.time.Instant.now().isAfter(java.time.Instant.parse(expiry)) } catch (_: Exception) { true }
            if (allowed && status == "active" && !expired) Result(true, "Approved", id)
            else Result(false, if (expired) "License expired." else "This tablet is awaiting administrator approval.", id)
        } catch (e: Exception) {
            Result(false, "Server verification failed: ${e.message ?: "network error"}", id)
        }
    }
    fun checkAsync(context: Context, callback: (Result) -> Unit) {
        val app = context.applicationContext
        io.execute { val r = check(app); (context as? android.app.Activity)?.runOnUiThread { callback(r) } }
    }
}
