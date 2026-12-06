package app.p2pcall.client.net

import android.util.Log
import app.p2pcall.client.crypto.Crypto
import app.p2pcall.client.crypto.Identity
import app.p2pcall.client.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 相手端末から届いた復号済みメッセージ */
data class PeerMessage(val type: String, val data: JSONObject, val ts: Long, val queued: Boolean)

enum class LinkState { OFFLINE, CONNECTING, ONLINE }

/**
 * シグナリングサーバーとの WebSocket。docs/PROTOCOL.md 3・4章。
 * hold(reason) している理由が 1 つでもある間は接続を保ち、切れたら間隔を空けて再接続する。
 */
class Signaling(private val store: Store, private val scope: CoroutineScope) {
    private val http = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).build()
    private var ws: WebSocket? = null
    private val reasons = mutableSetOf<String>()
    private var reconnectJob: Job? = null
    private var backoffMs = 1000L

    private val _state = MutableStateFlow(LinkState.OFFLINE)
    val state: StateFlow<LinkState> = _state
    private val _peerOnline = MutableStateFlow(false)
    val peerOnline: StateFlow<Boolean> = _peerOnline
    private val _messages = MutableSharedFlow<PeerMessage>(extraBufferCapacity = 64)
    val messages: SharedFlow<PeerMessage> = _messages
    private val _events = MutableSharedFlow<JSONObject>(extraBufferCapacity = 16)
    /** サーバーからの relay 以外の通知(unpaired / error など) */
    val events: SharedFlow<JSONObject> = _events
    private var iceWaiter: CompletableDeferred<JSONArray>? = null

    @Synchronized
    fun hold(reason: String) {
        reasons += reason
        if (ws == null) connect()
    }

    /** 一定時間だけ接続を保つ(通知で起こされた時など) */
    fun holdFor(reason: String, ms: Long) {
        hold(reason)
        scope.launch {
            delay(ms)
            release(reason)
        }
    }

    @Synchronized
    fun release(reason: String) {
        reasons -= reason
        if (reasons.isEmpty()) {
            reconnectJob?.cancel()
            ws?.close(1000, "idle")
            ws = null
            _state.value = LinkState.OFFLINE
        }
    }

    @Synchronized
    private fun connect() {
        val pairing = store.pairing.value ?: return
        _state.value = LinkState.CONNECTING
        val base = pairing.serverUrl.trimEnd('/').replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        val req = Request.Builder().url("$base/ws/${pairing.pairId}/${Identity.deviceId()}").build()
        ws = http.newWebSocket(req, Listener())
    }

    private fun scheduleReconnect() {
        synchronized(this) {
            ws = null
            _state.value = LinkState.OFFLINE
            _peerOnline.value = false
            if (reasons.isEmpty()) return
            reconnectJob?.cancel()
            val wait = backoffMs
            backoffMs = (backoffMs * 2).coerceAtMost(30_000)
            reconnectJob = scope.launch {
                delay(wait)
                synchronized(this@Signaling) { if (ws == null && reasons.isNotEmpty()) connect() }
            }
        }
    }

    /** 接続し直す(ネットワーク切り替え時など) */
    fun reconnectNow() {
        synchronized(this) {
            backoffMs = 1000
            ws?.cancel()
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== ws) return
            val m = runCatching { JSONObject(text) }.getOrNull() ?: return
            val pairing = store.pairing.value ?: return
            when (m.optString("t")) {
                "challenge" -> {
                    val sig = Identity.sign("p2pcall-auth:${pairing.pairId}:${m.getString("nonce")}")
                    webSocket.send(JSONObject().put("t", "auth").put("sig", sig).toString())
                }
                "auth.ok" -> {
                    backoffMs = 1000
                    _state.value = LinkState.ONLINE
                    _peerOnline.value = m.optBoolean("peerOnline")
                    _events.tryEmit(m)
                }
                "peer" -> _peerOnline.value = m.optBoolean("online")
                "relay" -> decrypt(m)
                "ice" -> iceWaiter?.complete(m.optJSONArray("iceServers") ?: JSONArray())
                "pong", "relay.ack", "push.ok" -> Unit
                else -> _events.tryEmit(m)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket === ws) {
                if (code == 4001) _events.tryEmit(JSONObject().put("t", "unpaired"))
                scheduleReconnect()
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w("Signaling", "failure: ${t.message}")
            if (webSocket === ws) scheduleReconnect()
        }
    }

    private fun aad(pairId: String) = "p2pcall-v1:$pairId".toByteArray()

    private fun decrypt(m: JSONObject) {
        val pairing = store.pairing.value ?: return
        val plain = runCatching {
            JSONObject(String(Crypto.open(pairing.key, Crypto.unb64u(m.getString("body")), aad(pairing.pairId))))
        }.getOrElse {
            store.addError("decrypt_failed", "受信データを復号できませんでした")
            return
        }
        if (!store.acceptRecvN(plain.optLong("n"))) {
            store.addError("replay", "古いメッセージを破棄しました")
            return
        }
        _messages.tryEmit(
            PeerMessage(plain.getString("type"), plain.optJSONObject("data") ?: JSONObject(), plain.optLong("ts"), m.optBoolean("queued")),
        )
    }

    /**
     * 相手に暗号化メッセージを送る。
     * @param store 相手がオフラインならサーバーに保存させる
     * @param push  相手がオフラインなら通知を送らせる("call" / "wake")
     */
    fun send(type: String, data: JSONObject = JSONObject(), store: Boolean = false, ttlSec: Int = 86400, push: String? = null, key: ByteArray? = null): Boolean {
        val pairing = this.store.pairing.value ?: return false
        val plain = JSONObject().put("type", type).put("n", this.store.nextSendN()).put("ts", System.currentTimeMillis()).put("data", data)
        val body = Crypto.b64u(Crypto.seal(key ?: pairing.key, plain.toString().toByteArray(), aad(pairing.pairId)))
        val msg = JSONObject().put("t", "relay").put("body", body).put("store", store).put("ttl", ttlSec)
        if (push != null) msg.put("push", push)
        return ws?.send(msg.toString()) ?: false
    }

    fun sendRaw(o: JSONObject): Boolean = ws?.send(o.toString()) ?: false

    /** TURN/STUN 情報をサーバーから取得(失敗時は空) */
    suspend fun fetchIceServers(): JSONArray {
        val w = CompletableDeferred<JSONArray>()
        iceWaiter = w
        if (!sendRaw(JSONObject().put("t", "ice"))) return JSONArray()
        return withTimeoutOrNull(5000) { w.await() } ?: JSONArray()
    }

    /** 接続して認証が終わるまで待つ */
    suspend fun awaitOnline(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (_state.value != LinkState.ONLINE) delay(100)
            true
        } ?: false
}
