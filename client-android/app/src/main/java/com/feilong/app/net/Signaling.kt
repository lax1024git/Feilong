package com.feilong.app.net

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class Signaling(
    private val api: Api,
    private val onMessage: (type: String, payload: JSONObject) -> Unit
) {
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    private var ws: WebSocket? = null
    @Volatile private var open = false
    private val pending = mutableListOf<String>()

    fun connect() {
        if (ws != null) return
        val req = Request.Builder().url(api.wsUrl()).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                open = true
                send("hello", JSONObject().put("deviceId", api.deviceId))
                synchronized(pending) {
                    pending.forEach { webSocket.send(it) }
                    pending.clear()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = JSONObject(text)
                onMessage(obj.optString("type"), obj.optJSONObject("payload") ?: JSONObject())
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                open = false
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                open = false
            }
        })
    }

    fun send(type: String, payload: JSONObject = JSONObject()) {
        val frame = JSONObject().put("type", type).put("payload", payload).toString()
        val sock = ws
        if (open && sock != null) {
            sock.send(frame)
        } else {
            synchronized(pending) {
                if (pending.size < 32) pending += frame
            }
        }
    }

    fun close() {
        open = false
        ws?.close(1000, "bye")
        ws = null
        synchronized(pending) { pending.clear() }
    }
}
