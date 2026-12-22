package com.feilong.app

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.feilong.app.host.ScreenCaptureService
import com.feilong.app.net.Api
import com.feilong.app.net.Signaling
import com.feilong.app.rtc.RtcSession
import com.feilong.app.ui.RemoteScreenView
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private val api = Api()
    private var signaling: Signaling? = null
    private var rtc: RtcSession? = null
    private var sessionId = ""
    @Volatile private var roleHost = false
    private val pendingIce = mutableListOf<Triple<String, String, Int>>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val projectionOnce = AtomicBoolean(false)
    private var landscape = false
    private var qualityIdx = 1
    private val qualities = listOf("smooth" to "流畅", "balanced" to "均衡", "sharp" to "高清")

    private lateinit var homePane: View
    private lateinit var remotePane: View
    private lateinit var hostBanner: View
    private lateinit var settingsPane: View
    private lateinit var settingsToggle: TextView
    private lateinit var remoteScreen: RemoteScreenView
    private lateinit var kbPanel: View
    private lateinit var connectingMask: View
    private lateinit var connectingText: TextView
    private lateinit var zoomBadge: TextView
    private lateinit var textCode: TextView
    private lateinit var textLog: TextView
    private lateinit var inputServer: EditText
    private lateinit var inputEmail: EditText
    private lateinit var inputPassword: EditText
    private lateinit var inputInvite: EditText
    private lateinit var inputKeys: EditText
    private lateinit var btnZoom: Button
    private lateinit var btnLand: Button
    private lateinit var btnQuality: Button

    private val prefs by lazy { getSharedPreferences("feilong", Context.MODE_PRIVATE) }

    private val screenCapture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode != RESULT_OK || res.data == null) {
            append("未授予投屏权限")
            return@registerForActivityResult
        }
        val data = res.data!!
        val code = res.resultCode
        projectionOnce.set(false)
        ScreenCaptureService.onReady = { mainHandler.post { beginProjection(code, data) } }
        try {
            startCaptureService()
        } catch (t: Throwable) {
            Log.e("Feilong", "start capture service", t)
            beginProjection(code, data)
        }
        mainHandler.postDelayed({
            if (ScreenCaptureService.projectionHolder == null) beginProjection(code, data)
        }, 500)
    }
    private val notifyPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            bindViews()
            loadPrefs()
        } catch (t: Throwable) {
            Log.e("Feilong", "onCreate", t)
            val tv = TextView(this)
            tv.text = "启动失败: ${t.javaClass.simpleName}\n${t.message}"
            tv.setTextColor(android.graphics.Color.WHITE)
            tv.setPadding(40, 80, 40, 40)
            setContentView(tv)
        }
    }

    private fun bindViews() {
        homePane = findViewById(R.id.homePane)
        remotePane = findViewById(R.id.remotePane)
        hostBanner = findViewById(R.id.hostBanner)
        settingsPane = findViewById(R.id.settingsPane)
        settingsToggle = findViewById(R.id.settingsToggle)
        remoteScreen = findViewById(R.id.remoteScreen)
        kbPanel = findViewById(R.id.kbPanel)
        connectingMask = findViewById(R.id.connectingMask)
        connectingText = findViewById(R.id.connectingText)
        zoomBadge = findViewById(R.id.zoomBadge)
        textCode = findViewById(R.id.textCode)
        textLog = findViewById(R.id.textLog)
        inputServer = findViewById(R.id.inputServer)
        inputEmail = findViewById(R.id.inputEmail)
        inputPassword = findViewById(R.id.inputPassword)
        inputInvite = findViewById(R.id.inputInvite)
        inputKeys = findViewById(R.id.inputKeys)
        btnZoom = findViewById(R.id.btnZoom)
        btnLand = findViewById(R.id.btnLand)
        btnQuality = findViewById(R.id.btnQuality)
        remoteScreen.onCtrl = { rtc?.sendCtrl(it) }
        remoteScreen.onZoomChanged = { pct ->
            if (pct > 105) {
                zoomBadge.visibility = View.VISIBLE
                zoomBadge.text = "$pct%"
            } else {
                zoomBadge.visibility = View.GONE
            }
        }

        findViewById<View>(R.id.settingsHeader).setOnClickListener {
            val open = settingsPane.visibility != View.VISIBLE
            settingsPane.visibility = if (open) View.VISIBLE else View.GONE
            settingsToggle.text = if (open) "收起" else "展开"
        }

        findViewById<Button>(R.id.btnRegister).setOnClickListener {
            syncBase(); savePrefs()
            thread {
                runCatching {
                    api.ensureReachable()
                    runOnUiThread { inputServer.setText(api.base) }
                    api.register(email(), password())
                    append("注册成功，请再点登录")
                }.onFailure { append(it.message ?: "注册失败") }
            }
        }
        findViewById<Button>(R.id.btnLogin).setOnClickListener {
            syncBase(); savePrefs()
            thread {
                runCatching {
                    api.ensureReachable()
                    runOnUiThread { inputServer.setText(api.base) }
                    api.login(email(), password())
                    append("登录成功")
                }.onFailure { append(it.message ?: "登录失败") }
            }
        }
        findViewById<Button>(R.id.btnBoot).setOnClickListener {
            ensureSignedInThen {
                api.registerDevice("Android")
                runOnUiThread { bindSignaling(); append("设备已连接 ${api.deviceId}") }
            }
        }
        findViewById<Button>(R.id.btnHost).setOnClickListener {
            roleHost = true
            ensureSignedInThen {
                api.registerDevice("Android")
                runOnUiThread {
                    bindSignaling()
                    if (Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notifyPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    screenCapture.launch(
                        (getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent()
                    )
                    signaling?.send("session.code")
                    append("正在获取会话码…")
                }
            }
        }
        findViewById<Button>(R.id.btnInvite).setOnClickListener {
            val code = inputInvite.text.toString().trim()
            if (code.length < 6) {
                append("请输入 6 位会话码")
                return@setOnClickListener
            }
            roleHost = false
            ensureSignedInThen {
                api.registerDevice("Android")
                runOnUiThread {
                    bindSignaling()
                    showRemote(true)
                    connectingMask.visibility = View.VISIBLE
                    connectingText.text = "正在连接电脑画面…"
                    signaling?.send("session.invite", JSONObject().put("code", code))
                    append("已发起连接 $code")
                }
            }
        }
        findViewById<Button>(R.id.btnA11y).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btnHostHangup).setOnClickListener { hangupSession() }
        findViewById<Button>(R.id.btnHangup).setOnClickListener { hangupSession() }
        findViewById<Button>(R.id.btnKb).setOnClickListener {
            kbPanel.visibility = if (kbPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        findViewById<Button>(R.id.btnMouseLeft).setOnClickListener { remoteScreen.mode = RemoteScreenView.Mode.Pointer }
        findViewById<Button>(R.id.btnMouseRight).setOnClickListener { remoteScreen.mode = RemoteScreenView.Mode.Right }
        findViewById<Button>(R.id.btnWheel).setOnClickListener { remoteScreen.mode = RemoteScreenView.Mode.Wheel }
        btnZoom.setOnClickListener {
            remoteScreen.toggleZoom()
            btnZoom.text = if (remoteScreen.currentZoomPercent() > 105) "适应" else "放大"
        }
        btnQuality.setOnClickListener {
            qualityIdx = (qualityIdx + 1) % qualities.size
            val (key, label) = qualities[qualityIdx]
            btnQuality.text = "画质·$label"
            rtc?.sendCtrl(JSONObject().put("t", "quality").put("a", key))
            append("画质: $label")
            prefs.edit().putInt("qualityIdx", qualityIdx).apply()
        }
        btnLand.setOnClickListener {
            landscape = !landscape
            requestedOrientation = if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
            btnLand.text = if (landscape) "竖屏" else "横屏"
        }
        findViewById<Button>(R.id.btnSendText).setOnClickListener {
            val t = inputKeys.text.toString()
            if (t.isNotEmpty()) {
                rtc?.sendCtrl(JSONObject().put("t", "key").put("a", "down").put("text", t))
                inputKeys.setText("")
            }
        }
        findViewById<Button>(R.id.btnBackspace).setOnClickListener { tapKey("Backspace") }
        findViewById<Button>(R.id.btnEnter).setOnClickListener { tapKey("Enter") }
        findViewById<Button>(R.id.btnEsc).setOnClickListener { tapKey("Escape") }
    }

    private fun ensureSignedInThen(block: () -> Unit) {
        syncBase(); savePrefs()
        thread {
            runCatching {
                if (api.token.isBlank()) {
                    if (email().isBlank() || password().isBlank()) {
                        error("请先在「账号与信令设置」填写邮箱密码")
                    }
                    api.ensureReachable()
                    runOnUiThread { inputServer.setText(api.base) }
                    runCatching { api.login(email(), password()) }
                        .recoverCatching { api.register(email(), password()); api.login(email(), password()) }
                        .getOrThrow()
                    append("已自动登录")
                } else {
                    api.ensureReachable()
                    runOnUiThread { inputServer.setText(api.base) }
                }
                block()
            }.onFailure { append(it.message ?: "连接失败") }
        }
    }

    private fun loadPrefs() {
        inputServer.setText(prefs.getString("server", api.base) ?: api.base)
        inputEmail.setText(prefs.getString("email", "") ?: "")
        inputPassword.setText(prefs.getString("password", "") ?: "")
        qualityIdx = prefs.getInt("qualityIdx", 1).coerceIn(0, qualities.lastIndex)
        btnQuality.text = "画质·${qualities[qualityIdx].second}"
        val hasAccount = !inputEmail.text.isNullOrBlank()
        settingsPane.visibility = if (hasAccount) View.GONE else View.VISIBLE
        settingsToggle.text = if (hasAccount) "展开" else "收起"
        syncBase(announce = false)
        inputServer.setText(api.base)
    }

    private fun savePrefs() {
        prefs.edit()
            .putString("server", inputServer.text.toString().trim())
            .putString("email", email())
            .putString("password", password())
            .apply()
    }

    private fun startCaptureService() {
        val i = Intent(this, ScreenCaptureService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun syncBase(announce: Boolean = true) {
        val typed = inputServer.text.toString().trim()
        if (typed.isNotBlank()) api.base = Api.normalize(typed)
        // 夜神填局域网 IP 时几乎必然失败，自动改成宿主机映射地址
        val b = api.base
        if (isEmulatorLike() && b.contains("192.168.")) {
            api.base = "http://10.0.3.2:8080"
            inputServer.setText(api.base)
            if (announce) append("夜神无法直连电脑局域网 IP，已改为 http://10.0.3.2:8080")
        }
    }

    private fun isEmulatorLike(): Boolean {
        val f = listOf(Build.FINGERPRINT, Build.PRODUCT, Build.MODEL, Build.MANUFACTURER, Build.BRAND)
            .joinToString(" ").lowercase()
        return f.contains("nox") || f.contains("bignox") || f.contains("vphone") ||
            f.contains("generic") || f.contains("emulator") || f.contains("sdk_gphone")
    }

    private fun email() = inputEmail.text.toString().trim()
    private fun password() = inputPassword.text.toString()

    private fun tapKey(code: String) {
        rtc?.sendCtrl(JSONObject().put("t", "key").put("a", "down").put("code", code))
        rtc?.sendCtrl(JSONObject().put("t", "key").put("a", "up").put("code", code))
    }

    private fun append(s: String) {
        runOnUiThread { textLog.text = s + "\n" + textLog.text }
    }

    private fun showRemote(on: Boolean) {
        remotePane.visibility = if (on) View.VISIBLE else View.GONE
        homePane.visibility = if (on) View.GONE else View.VISIBLE
        hostBanner.visibility = View.GONE
        if (!on) {
            remoteScreen.setFrame(null)
            connectingMask.visibility = View.GONE
            zoomBadge.visibility = View.GONE
        }
    }

    private fun beginProjection(resultCode: Int, data: Intent) {
        if (!projectionOnce.compareAndSet(false, true)) return
        try {
            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mgr.getMediaProjection(resultCode, data)
            if (proj == null) {
                projectionOnce.set(false)
                append("投屏失败")
                return
            }
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {}
            }, mainHandler)
            ScreenCaptureService.projectionHolder = proj
            ScreenCaptureService.onJpeg = { jpeg, id -> rtc?.sendFrame(jpeg, id) }
            startCaptureService()
        } catch (t: Throwable) {
            projectionOnce.set(false)
            Log.e("Feilong", "beginProjection", t)
            append("投屏失败: ${t.message}")
        }
    }

    private fun iceServers(): List<PeerConnection.IceServer> {
        syncBase()
        return runCatching {
            val t = api.turn()
            val urls = t.optJSONArray("urls") ?: return@runCatching RtcSession.stunOnly()
            val list = mutableListOf<PeerConnection.IceServer>()
            for (i in 0 until urls.length()) {
                val u = urls.getString(i)
                if (u.contains("127.0.0.1") || u.contains("localhost")) continue
                val b = PeerConnection.IceServer.builder(u)
                if (u.startsWith("turn")) {
                    b.setUsername(t.optString("username")).setPassword(t.optString("credential"))
                }
                list += b.createIceServer()
            }
            if (list.isEmpty()) RtcSession.stunOnly() else list
        }.getOrElse { RtcSession.stunOnly() }
    }

    private fun startRtc(asHost: Boolean, after: () -> Unit = {}) {
        roleHost = asHost
        thread {
            val servers = iceServers()
            runOnUiThread {
                runCatching {
                    rtc?.close()
                    rtc = RtcSession(
                        this, servers, asHost,
                        onLocalIce = { c ->
                            signaling?.send(
                                "webrtc.ice",
                                JSONObject()
                                    .put("sessionId", sessionId)
                                    .put("candidate", c.sdp)
                                    .put("sdpMid", c.sdpMid)
                                    .put("sdpMLineIndex", c.sdpMLineIndex)
                            )
                        },
                        onLocalSdp = { sdp ->
                            signaling?.send(
                                "webrtc.sdp",
                                JSONObject()
                                    .put("sessionId", sessionId)
                                    .put("sdp", sdp.description)
                                    .put("sdpType", sdp.type.canonicalForm())
                            )
                            append("已发送 ${sdp.type.canonicalForm()}")
                        },
                        onFrame = { jpeg ->
                            val opts = BitmapFactory.Options().apply {
                                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                                inScaled = false
                            }
                            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
                            runOnUiThread {
                                if (bmp != null) {
                                    remoteScreen.setFrame(bmp)
                                    connectingMask.visibility = View.GONE
                                } else {
                                    connectingText.text = "收到帧但解码失败(${jpeg.size}B)"
                                    append("JPEG 解码失败 size=${jpeg.size}")
                                }
                            }
                        },
                        onCtrl = {},
                        onIceState = { st ->
                            runOnUiThread {
                                append("ICE $st")
                                if (st.contains("DATA_OPEN") || st.contains("CTRL_OPEN") ||
                                    st == "CONNECTED" || st == "COMPLETED"
                                ) {
                                    connectingText.text = "通道已通，等待电脑画面…"
                                    val (key, _) = qualities[qualityIdx]
                                    rtc?.sendCtrl(JSONObject().put("t", "quality").put("a", key))
                                }
                                if (st == "FAILED" || st == "DISCONNECTED") {
                                    connectingText.text = "网络未连通 ($st)"
                                }
                            }
                        }
                    )
                    if (asHost) {
                        ScreenCaptureService.onJpeg = { jpeg, id -> rtc?.sendFrame(jpeg, id) }
                        if (ScreenCaptureService.projectionHolder != null) {
                            startCaptureService()
                        }
                    }
                    pendingIce.forEach { (c, mid, idx) -> rtc?.addIce(c, mid, idx) }
                    pendingIce.clear()
                    after()
                }.onFailure {
                    Log.e("Feilong", "startRtc", it)
                    append("RTC 失败: ${it.message}")
                    connectingText.text = "连接失败: ${it.message}"
                }
            }
        }
    }

    private fun bindSignaling() {
        syncBase()
        if (signaling != null) {
            return
        }
        signaling = Signaling(api) { type, payload ->
            runOnUiThread {
                append(type)
                try {
                    when (type) {
                        "session.code" -> {
                            textCode.text = payload.optString("code")
                            sessionId = payload.optString("sessionId")
                            append("新会话码 ${textCode.text}（可再次被连接）")
                        }
                        "session.incoming" -> {
                            sessionId = payload.optString("sessionId")
                            AlertDialog.Builder(this)
                                .setTitle("允许远程控制？")
                                .setMessage(payload.optString("fromName") + " 请求控制本机")
                                .setPositiveButton("允许") { _, _ ->
                                    signaling?.send("session.accept", JSONObject().put("sessionId", sessionId))
                                    hostBanner.visibility = View.VISIBLE
                                }
                                .setNegativeButton("拒绝") { _, _ ->
                                    signaling?.send(
                                        "session.reject",
                                        JSONObject().put("sessionId", sessionId).put("reason", "declined")
                                    )
                                }
                                .show()
                        }
                        "session.accepted" -> {
                            sessionId = payload.optString("sessionId")
                            if (!roleHost) {
                                showRemote(true)
                                connectingMask.visibility = View.VISIBLE
                                startRtc(false) { rtc?.createOffer() }
                            }
                        }
                        "webrtc.sdp" -> {
                            val sdp = payload.optString("sdp")
                            val st = payload.optString("sdpType")
                            sessionId = payload.optString("sessionId")
                            if (st == "offer") {
                                hostBanner.visibility = View.VISIBLE
                                if (ScreenCaptureService.projectionHolder == null) {
                                    screenCapture.launch(
                                        (getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager)
                                            .createScreenCaptureIntent()
                                    )
                                }
                                startRtc(true) { rtc?.handleOffer(sdp) }
                            } else {
                                rtc?.handleAnswer(sdp)
                            }
                        }
                        "webrtc.ice" -> {
                            val c = payload.optString("candidate")
                            val mid = payload.optString("sdpMid")
                            val idx = payload.optInt("sdpMLineIndex")
                            if (rtc == null) pendingIce.add(Triple(c, mid, idx))
                            else rtc?.addIce(c, mid, idx)
                        }
                        "error" -> append("信令错误: $payload")
                        "session.hangup", "session.rejected" -> hangupSession(send = false)
                    }
                } catch (e: Exception) {
                    Log.e("Feilong", "signal $type", e)
                    append("处理 $type 失败: ${e.message}")
                }
            }
        }
        signaling?.connect()
    }

    private fun hangupSession(send: Boolean = true) {
        val wasHost = roleHost
        if (send) {
            signaling?.send("session.hangup", JSONObject().put("sessionId", sessionId))
            rtc?.sendCtrl(JSONObject().put("t", "hangup"))
        }
        rtc?.close()
        rtc = null
        showRemote(false)
        hostBanner.visibility = View.GONE
        stopService(Intent(this, ScreenCaptureService::class.java))
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        landscape = false
        btnLand.text = "横屏"
        btnZoom.text = "放大"
        // 被控端：服务端会推新码；若未推到则主动再申请一次
        if (wasHost) {
            roleHost = true
            signaling?.send("session.code")
        }
    }
}
