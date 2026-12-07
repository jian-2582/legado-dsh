package io.legado.app.web.dsh

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One browser connection maps to one runtime mux; no extra Flutter engine. */
internal class DshProxyWebSocket(private val request: NanoHTTPD.IHTTPSession) :
    NanoWSD.WebSocket(request) {
    @Volatile private var upstream: WebSocket? = null
    private val ended = AtomicBoolean(false)
    private val heartbeat = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onOpen() {
        try {
            upstream = DshWebGateway.client.newWebSocket(DshWebGateway.upstream(request, websocket = true),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (ended.get()) webSocket.cancel()
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!DshWebGateway.authorized(request)) { finish(); return }
                        try { send(text) } catch (_: IOException) { finish() }
                    }
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (!DshWebGateway.authorized(request)) { finish(); return }
                        try { send(bytes.toByteArray()) } catch (_: IOException) { finish() }
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, "")
                        finish()
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { finish() }
                })
            if (ended.get()) upstream?.cancel() else heartbeat.launch {
                try {
                    while (isActive) {
                        delay(15_000)
                        if (!isOpen || !DshWebGateway.authorized(request)) { finish(); break }
                        ping(byteArrayOf())
                    }
                } catch (_: IOException) { finish() }
            }
        } catch (_: Exception) { finish() }
    }
    override fun onMessage(message: NanoWSD.WebSocketFrame) {
        if (ended.get() || !DshWebGateway.authorized(request)) { finish(); return }
        val accepted = when (message.opCode) {
            NanoWSD.WebSocketFrame.OpCode.Text -> upstream?.send(message.textPayload)
            NanoWSD.WebSocketFrame.OpCode.Binary -> upstream?.send(message.binaryPayload.toByteString())
            else -> true
        }
        if (accepted != true) finish()
    }
    private fun finish() {
        if (!ended.compareAndSet(false, true)) return
        heartbeat.cancel()
        upstream?.cancel()
        try { close(NanoWSD.WebSocketFrame.CloseCode.GoingAway, "DSH connection closed", false) } catch (_: IOException) { }
    }
    override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode, reason: String, initiatedByRemote: Boolean) {
        ended.set(true)
        heartbeat.cancel()
        upstream?.close(1000, "")
        upstream = null
    }
    override fun onPong(pong: NanoWSD.WebSocketFrame) { }
    override fun onException(exception: IOException) { finish() }
}
