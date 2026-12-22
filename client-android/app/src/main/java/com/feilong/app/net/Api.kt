package com.feilong.app.net

import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class Api {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .proxy(java.net.Proxy.NO_PROXY)
        .build()

    var base = defaultBase()
    var token = ""
    var deviceId = ""

    private val json = "application/json; charset=utf-8".toMediaType()

    fun register(email: String, password: String) = auth("/api/v1/auth/register", email, password)
    fun login(email: String, password: String) = auth("/api/v1/auth/login", email, password)

    private fun auth(path: String, email: String, password: String): JSONObject {
        ensureReachable()
        val body = JSONObject().put("email", email).put("password", password).toString()
        val req = Request.Builder().url(normalize(base) + path).post(body.toRequestBody(json)).build()
        return try {
            client.newCall(req).execute().use { res ->
                val obj = parse(res)
                token = obj.optString("token")
                if (token.isBlank()) error("登录失败，未返回 token")
                obj
            }
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(netErr(e))
        }
    }

    fun registerDevice(name: String, platform: String = "android"): JSONObject {
        if (token.isBlank()) error("请先点「登录」，成功后再点「注册设备并连接」")
        ensureReachable()
        val body = JSONObject().put("name", name).put("platform", platform).toString()
        val req = Request.Builder()
            .url(normalize(base) + "/api/v1/devices")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody(json))
            .build()
        return try {
            client.newCall(req).execute().use { res ->
                val obj = parse(res)
                deviceId = obj.optString("id").ifBlank { obj.optString("ID") }
                if (deviceId.isBlank()) error("注册设备失败")
                obj
            }
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(netErr(e))
        }
    }

    fun turn(): JSONObject {
        val req = Request.Builder()
            .url(normalize(base) + "/api/v1/turn")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        return try {
            client.newCall(req).execute().use { parse(it) }
        } catch (_: Exception) {
            JSONObject().put("urls", org.json.JSONArray().put("stun:stun.l.google.com:19302"))
        }
    }

    /** 探测可用信令地址；夜神优先 10.0.3.2，真机用局域网 IP。 */
    fun probeAndPick(): String {
        val tried = mutableListOf<String>()
        for (u in candidateBases()) {
            tried += u
            if (pingHealth(u)) {
                base = u
                return u
            }
        }
        error(
            "连不上信令（已试: ${tried.joinToString()}）。" +
                "夜神请填 http://10.0.3.2:8080 ；真机填 http://电脑局域网IP:8080 ；并确认电脑服务已开"
        )
    }

    fun ensureReachable() {
        base = normalize(base)
        if (pingHealth(base)) return
        probeAndPick()
    }

    private fun candidateBases(): List<String> {
        val out = linkedSetOf<String>()
        out += normalize(base)
        // Nox / 模拟器访问宿主机
        out += "http://10.0.3.2:8080"
        out += "http://10.0.2.2:8080"
        out += "http://127.0.0.1:8080"
        out += "http://192.168.56.1:8080"
        // 用户若填了局域网 IP，保留；另外补常见网段网关无意义，靠用户输入
        return out.toList()
    }

    private fun pingHealth(baseUrl: String): Boolean {
        return try {
            val req = Request.Builder().url(normalize(baseUrl) + "/healthz").get().build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    fun wsUrl(): String {
        val ws = normalize(base).replace("http://", "ws://").replace("https://", "wss://")
        return "$ws/api/v1/ws?token=$token"
    }

    private fun parse(res: Response): JSONObject {
        val raw = res.body?.string().orEmpty().ifBlank { "{}" }
        val obj = runCatching { JSONObject(raw) }.getOrElse { JSONObject().put("error", raw) }
        val err = obj.optString("error")
        if (!res.isSuccessful || err.isNotBlank()) {
            throw IllegalStateException(friendly(if (err.isNotBlank()) err else "http ${res.code}", res.code))
        }
        return obj
    }

    companion object {
        fun normalize(url: String): String {
            var u = url.trim()
            if (u.isEmpty()) return defaultBase()
            if (!u.startsWith("http://") && !u.startsWith("https://")) {
                u = "http://$u"
            }
            return u.trimEnd('/')
        }

        fun defaultBase(): String {
            val f = listOf(Build.FINGERPRINT, Build.PRODUCT, Build.MODEL, Build.MANUFACTURER, Build.BRAND)
                .joinToString(" ").lowercase()
            return when {
                f.contains("nox") || f.contains("bignox") || f.contains("vphone") -> "http://10.0.3.2:8080"
                f.contains("genymotion") -> "http://10.0.3.2:8080"
                f.contains("generic") || f.contains("emulator") || f.contains("sdk_gphone") -> "http://10.0.2.2:8080"
                else -> "http://10.0.3.2:8080"
            }
        }

        fun friendly(err: String, code: Int = 0): String = when {
            err == "unauthorized" || code == 401 -> "请先登录（未登录会被判定为没有权限）"
            err == "invalid credentials" -> "邮箱或密码错误"
            err == "email already registered" -> "邮箱已注册，请直接登录"
            err == "invalid email or password" -> "邮箱为空或密码不足 6 位"
            else -> err
        }

        fun netErr(e: Exception): String {
            val m = (e.message ?: e.javaClass.simpleName).lowercase()
            return when {
                m.contains("cleartext") -> "明文 HTTP 被拦截，请用本版 APK"
                m.contains("failed to connect") || m.contains("connection refused") ||
                    m.contains("timeout") || m.contains("unreachable") ->
                    "连不上信令。夜神请用 http://10.0.3.2:8080（不要用电脑局域网 IP）；真机才用 http://192.168.x.x:8080"
                else -> "网络错误: ${e.message}"
            }
        }
    }
}
