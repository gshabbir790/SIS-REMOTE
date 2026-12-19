package com.gshabbir.sisassistant

import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * SIS Assistant device licensing. Uses the same Firebase project as GPS Camera,
 * but isolated collections: sis_devices, sis_schools, sis_config, sis_runs, sis_commands.
 * Device access is fail-closed when licensing is enabled and the server cannot be reached.
 */
object DeviceLicense {
    private const val PROJECT = "gps-camera-9af65"
    private const val API_KEY = "AIzaSyALtNdUPsCIQ5jK84C0JLp_r0hJHgLMVMQ"
    private const val BASE = "https://firestore.googleapis.com/v1/projects/$PROJECT/databases/(default)/documents"
    private val io = Executors.newSingleThreadExecutor()

    data class Result(val allowed: Boolean, val message: String, val deviceId: String)

    fun deviceId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: ""

    private fun request(method: String, path: String, body: JSONObject? = null): Pair<Int,String> {
        val c = (URL("$BASE$path?key=$API_KEY").openConnection() as HttpURLConnection)
        c.requestMethod = method
        c.connectTimeout = 10000
        c.readTimeout = 10000
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type","application/json")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        return code to text
    }

    private fun s(v: String) = JSONObject().put("stringValue",v)
    private fun b(v: Boolean) = JSONObject().put("booleanValue",v)

    fun check(context: Context): Result {
        val id = deviceId(context)
        if (id.isBlank()) return Result(false,"Could not identify this tablet.",id)
        return try {
            val cfgResp = request("GET","/sis_config/app")
            val required = if (cfgResp.first == 200) {
                JSONObject(cfgResp.second).optJSONObject("fields")?.optJSONObject("licenseRequired")?.optBoolean("booleanValue",true) ?: true
            } else cfgResp.first != 404 // if config missing, licensing remains off during initial rollout
            if (!required) return Result(true,"Licensing is not enabled yet.",id)

            val path = "/sis_devices/$id"
            var resp = request("GET",path)
            if (resp.first == 404) {
                val fields = JSONObject()
                    .put("deviceId",s(id))
                    .put("model",s(android.os.Build.MODEL ?: "Android tablet"))
                    .put("androidVersion",s(android.os.Build.VERSION.RELEASE ?: ""))
                    .put("appVersion",s("0.1"))
                    .put("status",s("pending"))
                    .put("allowed",b(false))
                val doc = JSONObject().put("fields",fields)
                request("POST","/sis_devices?documentId=$id",doc)
                resp = request("GET",path)
            }
            if (resp.first != 200) return Result(false,"Unable to verify this tablet. Connect to the internet and try again.",id)
            val fields = JSONObject(resp.second).optJSONObject("fields") ?: JSONObject()
            val allowed = fields.optJSONObject("allowed")?.optBoolean("booleanValue",false) ?: false
            val status = fields.optJSONObject("status")?.optString("stringValue","pending") ?: "pending"
            val school = fields.optJSONObject("schoolId")?.optString("stringValue","") ?: ""
            // Heartbeat is deliberately best-effort; device cannot change allowed/status.
            val patch = JSONObject().put("fields",JSONObject()
                .put("lastSeen",JSONObject().put("timestampValue",java.time.Instant.now().toString()))
                .put("model",s(android.os.Build.MODEL ?: "Android tablet"))
                .put("appVersion",s("0.1")))
            request("PATCH",path+"?updateMask.fieldPaths=lastSeen&updateMask.fieldPaths=model&updateMask.fieldPaths=appVersion",patch)
            val expiry = fields.optJSONObject("expiry")?.optString("timestampValue")
            val expired = try { expiry != null && java.time.Instant.now().isAfter(java.time.Instant.parse(expiry)) } catch (_:Exception) { false }
            if (allowed && status == "active" && !expired) Result(true,"Approved",id)
            else Result(false,if (expired) "License expired." else "This tablet is awaiting administrator approval.",id)
        } catch (e: Exception) {
            Result(false,"Server verification failed: ${e.message ?: "network error"}",id)
        }
    }

    fun checkAsync(context: Context, callback: (Result)->Unit) {
        val app = context.applicationContext
        io.execute { val r=check(app); (context as? android.app.Activity)?.runOnUiThread { callback(r) } }
    }
}
