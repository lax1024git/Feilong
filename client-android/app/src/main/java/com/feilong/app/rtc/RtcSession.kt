package com.feilong.app.rtc

import android.content.Context
import android.util.Log
import com.feilong.app.host.RemoteInputService
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RtcSession(
    context: Context,
    iceServers: List<PeerConnection.IceServer>,
    private val asHost: Boolean,
    private val onLocalIce: (IceCandidate) -> Unit,
    private val onLocalSdp: (SessionDescription) -> Unit,
    private val onFrame: (ByteArray) -> Unit,
    private val onCtrl: (JSONObject) -> Unit,
    private val onIceState: (String) -> Unit = {}
) {
    private val factory: PeerConnectionFactory
    private val pc: PeerConnection
    private var ctrl: DataChannel? = null
    private var screen: DataChannel? = null
    private val pendingIce = mutableListOf<IceCandidate>()
    @Volatile private var remoteReady = false
    @Volatile private var lastJpeg: ByteArray? = null
    private val pendingCtrl = mutableListOf<JSONObject>()

    init {
        ensureFactory(context.applicationContext)
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        val rtc = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }
        pc = factory.createPeerConnection(rtc, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                runCatching { onLocalIce(c) }
            }
            override fun onDataChannel(dc: DataChannel) { bind(dc) }
            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                onIceState(state?.name ?: "unknown")
            }
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: org.webrtc.MediaStream?) {}
            override fun onRemoveStream(p0: org.webrtc.MediaStream?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(p0: org.webrtc.RtpReceiver?, p1: Array<out org.webrtc.MediaStream>?) {}
        }) ?: error("PeerConnection 创建失败")
        fun negotiated(id: Int) = DataChannel.Init().apply {
            negotiated = true
            this.id = id
            ordered = true
        }
        bind(pc.createDataChannel("feilong-ctrl", negotiated(0)))
        bind(pc.createDataChannel("feilong-screen", negotiated(1)))
    }

    private fun bind(dc: DataChannel) {
        when (dc.label()) {
            "feilong-ctrl" -> {
                ctrl = dc
                dc.registerObserver(textObserver(dc, onOpen = {
                    onIceState("CTRL_OPEN")
                    synchronized(pendingCtrl) {
                        pendingCtrl.forEach { sendCtrl(it) }
                        pendingCtrl.clear()
                    }
                }) { txt ->
                    val obj = runCatching { JSONObject(txt) }.getOrNull() ?: return@textObserver
                    if (asHost) {
                        if (obj.optString("t") == "nav") {
                            when (obj.optString("a")) {
                                "back" -> RemoteInputService.instance?.performBack()
                                "home" -> RemoteInputService.instance?.performHome()
                            }
                        } else {
                            RemoteInputService.instance?.inject(obj)
                        }
                    } else {
                        onCtrl(obj)
                    }
                })
            }
            "feilong-screen" -> {
                screen = dc
                dc.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(p0: Long) {}
                    override fun onStateChange() {
                        if (dc.state() == DataChannel.State.OPEN) {
                            onIceState("DATA_OPEN")
                            lastJpeg?.let { sendFrame(it, 0) }
                        }
                    }
                    override fun onMessage(buf: DataChannel.Buffer) {
                        if (asHost) return
                        val data = buf.data
                        val bytes = ByteArray(data.remaining())
                        data.get(bytes)
                        if (bytes.size > 8 &&
                            bytes[0] == 'F'.code.toByte() &&
                            bytes[1] == 'L'.code.toByte() &&
                            bytes[2] == 'J'.code.toByte() &&
                            bytes[3] == '1'.code.toByte()
                        ) {
                            onFrame(bytes.copyOfRange(8, bytes.size))
                        } else {
                            Log.w(TAG, "screen msg ignored size=${bytes.size}")
                        }
                    }
                })
            }
        }
    }

    fun sendFrame(jpeg: ByteArray, id: Int) {
        lastJpeg = jpeg
        val dc = screen ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val pkt = ByteArray(8 + jpeg.size)
        pkt[0] = 'F'.code.toByte(); pkt[1] = 'L'.code.toByte(); pkt[2] = 'J'.code.toByte(); pkt[3] = '1'.code.toByte()
        ByteBuffer.wrap(pkt, 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(id)
        System.arraycopy(jpeg, 0, pkt, 8, jpeg.size)
        runCatching { dc.send(DataChannel.Buffer(ByteBuffer.wrap(pkt), true)) }
    }

    fun sendCtrl(obj: JSONObject) {
        val dc = ctrl
        if (dc == null || dc.state() != DataChannel.State.OPEN) {
            synchronized(pendingCtrl) {
                if (pendingCtrl.size < 64) pendingCtrl += obj
            }
            return
        }
        runCatching { dc.send(DataChannel.Buffer(ByteBuffer.wrap(obj.toString().toByteArray()), false)) }
    }

    fun createOffer() {
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                pc.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {
                        remoteReady = true
                        flushIce()
                        onLocalSdp(sdp)
                    }
                    override fun onCreateFailure(p0: String?) {}
                    override fun onSetFailure(p0: String?) { Log.w(TAG, "setLocal fail $p0") }
                }, sdp)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(p0: String?) { Log.w(TAG, "createOffer fail $p0") }
            override fun onSetFailure(p0: String?) {}
        }, MediaConstraints())
    }

    fun handleOffer(sdp: String) {
        val offer = SessionDescription(SessionDescription.Type.OFFER, sdp)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() {
                remoteReady = true
                flushIce()
                pc.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(answer: SessionDescription) {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onSetSuccess() {
                                remoteReady = true
                                flushIce()
                                onLocalSdp(answer)
                            }
                            override fun onCreateFailure(p0: String?) {}
                            override fun onSetFailure(p0: String?) { Log.w(TAG, "setLocal answer fail $p0") }
                        }, answer)
                    }
                    override fun onSetSuccess() {}
                    override fun onCreateFailure(p0: String?) { Log.w(TAG, "createAnswer fail $p0") }
                    override fun onSetFailure(p0: String?) {}
                }, MediaConstraints())
            }
            override fun onCreateFailure(p0: String?) {}
            override fun onSetFailure(p0: String?) { Log.w(TAG, "setRemote offer fail $p0") }
        }, offer)
    }

    fun handleAnswer(sdp: String) {
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() {
                remoteReady = true
                flushIce()
            }
            override fun onCreateFailure(p0: String?) {}
            override fun onSetFailure(p0: String?) { Log.w(TAG, "setRemote answer fail $p0") }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    fun addIce(candidate: String, mid: String, index: Int) {
        if (candidate.isBlank()) return
        val ice = IceCandidate(mid, index, candidate)
        if (!remoteReady) {
            pendingIce.add(ice)
            return
        }
        runCatching { pc.addIceCandidate(ice) }
    }

    private fun flushIce() {
        pendingIce.forEach { runCatching { pc.addIceCandidate(it) } }
        pendingIce.clear()
    }

    fun close() {
        runCatching { ctrl?.dispose() }
        runCatching { screen?.dispose() }
        runCatching { pc.close() }
        runCatching { factory.dispose() }
        ctrl = null
        screen = null
    }

    private val noopSdp = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }

    companion object {
        private const val TAG = "FeilongRtc"
        @Volatile private var nativeInited = false

        fun ensureFactory(context: Context) {
            if (nativeInited) return
            synchronized(this) {
                if (nativeInited) return
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions()
                )
                nativeInited = true
            }
        }

        fun stunOnly(): List<PeerConnection.IceServer> = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
        )
    }
}

private fun textObserver(dc: DataChannel, onOpen: () -> Unit = {}, onText: (String) -> Unit) = object : DataChannel.Observer {
    override fun onBufferedAmountChange(p0: Long) {}
    override fun onStateChange() {
        if (dc.state() == DataChannel.State.OPEN) onOpen()
    }
    override fun onMessage(buf: DataChannel.Buffer) {
        val data = buf.data
        val bytes = ByteArray(data.remaining())
        data.get(bytes)
        onText(String(bytes))
    }
}

private fun binObserver(onBytes: (ByteArray) -> Unit) = object : DataChannel.Observer {
    override fun onBufferedAmountChange(p0: Long) {}
    override fun onStateChange() {}
    override fun onMessage(buf: DataChannel.Buffer) {
        val data = buf.data
        val bytes = ByteArray(data.remaining())
        data.get(bytes)
        onBytes(bytes)
    }
}
