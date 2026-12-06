package app.p2pcall.client.call

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import app.p2pcall.client.data.Settings
import app.p2pcall.client.data.Store
import app.p2pcall.client.net.LinkState
import app.p2pcall.client.net.PeerMessage
import app.p2pcall.client.net.Signaling
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed class CallState {
    data object Idle : CallState()
    data class Outgoing(val callId: String, val ringing: Boolean) : CallState()
    data class Incoming(val callId: String, val peerName: String) : CallState()
    data class Connecting(val callId: String) : CallState()
    data class Active(val callId: String, val startedAt: Long, val reconnecting: Boolean = false) : CallState()
    data class Ended(val reason: EndReason) : CallState()
}

enum class EndReason { NORMAL, REJECTED, BUSY, NO_ANSWER, FAILED, OFFLINE, CANCELLED, SUSPENDED, DND }

/** 音声通話 1 本を管理する。WebRTC は音声のみ、SDP は ICE 収集後にまとめて送る(非トリクル)。 */
class CallManager(
    private val ctx: Context,
    private val store: Store,
    private val signaling: Signaling,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = _state
    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted
    private val _speaker = MutableStateFlow(true)
    val speaker: StateFlow<Boolean> = _speaker

    /** 着信・終了など UI 側に知らせたい出来事(着信音、音声案内用) */
    var listener: ((CallEvent) -> Unit)? = null

    private val audio = ctx.getSystemService(AudioManager::class.java)
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var pc: PeerConnection? = null
    private var source: AudioSource? = null
    private var track: AudioTrack? = null
    private var isCaller = false
    private var pendingOffer: String? = null
    private var timeoutJob: Job? = null
    private var restartJob: Job? = null
    private var restartTries = 0
    private var gatherDone: CompletableDeferred<Unit>? = null
    private var currentNetwork: Network? = null

    private val settings: Settings get() = store.settings.value

    init {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx).createInitializationOptions())
        scope.launch { signaling.messages.collect { onPeerMessage(it) } }
        watchNetwork()
    }

    // ------------------------------------------------------------------ 発信
    fun call() {
        if (_state.value !is CallState.Idle && _state.value !is CallState.Ended) return
        if (store.pairing.value == null) return
        if (settings.suspended) {
            end(EndReason.SUSPENDED, notify = false)
            return
        }
        val callId = UUID.randomUUID().toString()
        isCaller = true
        _state.value = CallState.Outgoing(callId, ringing = false)
        listener?.invoke(CallEvent.OutgoingStarted)
        scope.launch {
            signaling.hold("call")
            if (!signaling.awaitOnline(10_000)) {
                fail("server_unreachable", "サーバーにつながりません", EndReason.OFFLINE)
                return@launch
            }
            runCatching {
                createPeer()
                val offer = createLocal(offer = true, iceRestart = false)
                signaling.send(
                    "call.offer",
                    JSONObject().put("callId", callId).put("sdp", offer).put("name", store.myName),
                    store = true, ttlSec = 60, push = "call",
                )
                startTimeout(callId, settings.connectTimeoutSec * 1000L + 30_000L, EndReason.NO_ANSWER)
            }.onFailure { fail("webrtc_error", "通話の準備に失敗しました: ${it.message}", EndReason.FAILED) }
        }
    }

    // ------------------------------------------------------------------ 着信
    fun answer() {
        val s = _state.value as? CallState.Incoming ?: return
        val offer = pendingOffer ?: return
        _state.value = CallState.Connecting(s.callId)
        listener?.invoke(CallEvent.Answered)
        scope.launch {
            runCatching {
                createPeer()
                setRemote(SessionDescription.Type.OFFER, offer)
                val answer = createLocal(offer = false, iceRestart = false)
                signaling.send("call.answer", JSONObject().put("callId", s.callId).put("sdp", answer))
                startTimeout(s.callId, settings.connectTimeoutSec * 1000L, EndReason.FAILED)
            }.onFailure { fail("webrtc_error", "通話の接続に失敗しました: ${it.message}", EndReason.FAILED) }
        }
    }

    fun reject() {
        val s = _state.value as? CallState.Incoming ?: return
        signaling.send("call.reject", JSONObject().put("callId", s.callId).put("reason", "declined"))
        store.addCall("in", "rejected", 0)
        end(EndReason.REJECTED, notify = false)
    }

    fun hangUp() {
        when (val s = _state.value) {
            is CallState.Outgoing -> {
                signaling.send("call.cancel", JSONObject().put("callId", s.callId), store = true, ttlSec = 60)
                signaling.sendRaw(JSONObject().put("t", "ring.stop"))
                store.addCall("out", "cancelled", 0)
                end(EndReason.CANCELLED, notify = false)
            }
            is CallState.Connecting -> {
                signaling.send("call.end", JSONObject().put("callId", s.callId))
                end(EndReason.NORMAL, notify = false)
            }
            is CallState.Active -> {
                signaling.send("call.end", JSONObject().put("callId", s.callId))
                logActive(s)
                end(EndReason.NORMAL, notify = false)
            }
            is CallState.Incoming -> reject()
            else -> Unit
        }
    }

    fun setMuted(m: Boolean) {
        _muted.value = m
        track?.setEnabled(!m)
    }

    fun setSpeaker(on: Boolean) {
        _speaker.value = on
        routeAudio()
        applyVolume()
    }

    /** 送受信した音声パケット数・バイト数(通話品質の確認・自動テスト用) */
    fun statsSnapshot(cb: (Map<String, Long>) -> Unit) {
        val pc = pc ?: return cb(emptyMap())
        pc.getStats { report ->
            val out = mutableMapOf<String, Long>()
            for (s in report.statsMap.values) {
                if (s.members["kind"] != "audio") continue
                val keys = when (s.type) {
                    "inbound-rtp" -> listOf("packetsReceived", "bytesReceived", "packetsLost")
                    "outbound-rtp" -> listOf("packetsSent", "bytesSent")
                    else -> emptyList()
                }
                for (k in keys) out[k] = (out[k] ?: 0L) + ((s.members[k] as? Number)?.toLong() ?: 0L)
            }
            cb(out)
        }
    }

    /** 通話中に届いた音量設定などを即時反映する */
    fun applyLiveSettings() {
        if (_state.value is CallState.Active) applyVolume()
    }

    // ------------------------------------------------------------------ 受信処理
    private fun onPeerMessage(m: PeerMessage) {
        val callId = m.data.optString("callId")
        when (m.type) {
            "call.offer" -> onOffer(m, callId)
            "call.ringing" -> (_state.value as? CallState.Outgoing)?.takeIf { it.callId == callId }?.let {
                _state.value = it.copy(ringing = true)
                listener?.invoke(CallEvent.PeerRinging)
            }
            "call.answer" -> {
                val s = _state.value as? CallState.Outgoing ?: return
                if (s.callId != callId) return
                _state.value = CallState.Connecting(callId)
                scope.launch {
                    runCatching { setRemote(SessionDescription.Type.ANSWER, m.data.getString("sdp")) }
                        .onFailure { fail("webrtc_error", "相手の応答を処理できません", EndReason.FAILED) }
                }
                startTimeout(callId, settings.connectTimeoutSec * 1000L, EndReason.FAILED)
            }
            "call.reject" -> if (currentCallId() == callId) {
                val reason = when (m.data.optString("reason")) {
                    "busy" -> EndReason.BUSY
                    "dnd" -> EndReason.DND
                    "suspended" -> EndReason.SUSPENDED
                    else -> EndReason.REJECTED
                }
                store.addCall("out", "rejected", 0)
                end(reason, notify = false)
            }
            "call.cancel" -> if (currentCallId() == callId) {
                if (_state.value is CallState.Incoming) {
                    store.addCall("in", "missed", 0)
                    listener?.invoke(CallEvent.Missed)
                }
                end(EndReason.CANCELLED, notify = false)
            }
            "call.end" -> if (currentCallId() == callId) {
                (_state.value as? CallState.Active)?.let { logActive(it) }
                end(EndReason.NORMAL, notify = false)
            }
            "call.restart" -> if (currentCallId() == callId) onRestart(m.data)
        }
    }

    private fun onOffer(m: PeerMessage, callId: String) {
        val name = m.data.optString("name").ifBlank { store.pairing.value?.peerName ?: "" }
        // 60 秒以上前の着信は不在着信として扱う
        if (System.currentTimeMillis() - m.ts > 60_000) {
            store.addCall("in", "missed", 0)
            listener?.invoke(CallEvent.Missed)
            return
        }
        val busy = _state.value !is CallState.Idle && _state.value !is CallState.Ended
        val reason = when {
            busy -> "busy"
            settings.suspended -> "suspended"
            settings.rejectAll -> "declined"
            inDnd() -> "dnd"
            else -> null
        }
        if (reason != null) {
            signaling.send("call.reject", JSONObject().put("callId", callId).put("reason", reason))
            if (!busy) {
                store.addCall("in", "missed", 0)
                listener?.invoke(CallEvent.Missed)
            }
            return
        }
        isCaller = false
        pendingOffer = m.data.getString("sdp")
        signaling.hold("call")
        _state.value = CallState.Incoming(callId, name)
        signaling.send("call.ringing", JSONObject().put("callId", callId))
        listener?.invoke(CallEvent.IncomingRing(name))
        startTimeout(callId, 45_000, EndReason.NO_ANSWER)
    }

    private fun inDnd(): Boolean {
        if (!settings.dndEnabled) return false
        fun mins(s: String) = s.split(":").let { (it[0].toIntOrNull() ?: 0) * 60 + (it.getOrNull(1)?.toIntOrNull() ?: 0) }
        val now = java.util.Calendar.getInstance().let { it.get(java.util.Calendar.HOUR_OF_DAY) * 60 + it.get(java.util.Calendar.MINUTE) }
        val a = mins(settings.dndStart)
        val b = mins(settings.dndEnd)
        return if (a <= b) now in a until b else now >= a || now < b
    }

    private fun currentCallId(): String? = when (val s = _state.value) {
        is CallState.Outgoing -> s.callId
        is CallState.Incoming -> s.callId
        is CallState.Connecting -> s.callId
        is CallState.Active -> s.callId
        else -> null
    }

    // ------------------------------------------------------------------ WebRTC
    private suspend fun createPeer() {
        val s = settings
        adm = JavaAudioDeviceModule.builder(ctx)
            .setUseHardwareAcousticEchoCanceler(s.echoCancellation)
            .setUseHardwareNoiseSuppressor(s.noiseSuppression)
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory()

        val servers = mutableListOf<PeerConnection.IceServer>()
        if (s.stunUrls.isNotEmpty()) servers += PeerConnection.IceServer.builder(s.stunUrls).createIceServer()
        if (s.turnEnabled) servers += parseIce(signaling.fetchIceServers())

        val cfg = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceTransportsType = if (s.forceRelay || !s.p2pFirst) PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL
            audioJitterBufferMaxPackets = s.jitterBufferMaxPackets
            audioJitterBufferFastAccelerate = true
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", s.echoCancellation.toString()))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", s.noiseSuppression.toString()))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", s.autoGainControl.toString()))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
        }
        source = factory!!.createAudioSource(constraints)
        track = factory!!.createAudioTrack("audio0", source).apply { setEnabled(!_muted.value) }
        gatherDone = CompletableDeferred()
        pc = factory!!.createPeerConnection(cfg, Observer()) ?: error("PeerConnection を作れません")
        pc!!.addTrack(track, listOf("stream0"))
        pc!!.senders.firstOrNull()?.let { sender ->
            val p = sender.parameters
            p.encodings.forEach { it.maxBitrateBps = s.effectiveBitrate }
            sender.setParameters(p)
        }
        startAudio()
    }

    private fun parseIce(a: JSONArray): List<PeerConnection.IceServer> = (0 until a.length()).mapNotNull { i ->
        val o = a.optJSONObject(i) ?: return@mapNotNull null
        val urls = o.opt("urls").let { u ->
            when (u) {
                is JSONArray -> (0 until u.length()).map { u.getString(it) }
                is String -> listOf(u)
                else -> emptyList()
            }
        }.filter { it.startsWith("turn") } // STUN は設定値を使う
        if (urls.isEmpty()) return@mapNotNull null
        PeerConnection.IceServer.builder(urls)
            .setUsername(o.optString("username"))
            .setPassword(o.optString("credential"))
            .createIceServer()
    }

    private suspend fun createLocal(offer: Boolean, iceRestart: Boolean): String {
        val pc = pc ?: error("no pc")
        val c = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            if (iceRestart) mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        }
        gatherDone = CompletableDeferred()
        val sdp = suspendCancellableCoroutine<SessionDescription> { cont ->
            val obs = object : SdpObs() {
                override fun onCreateSuccess(d: SessionDescription) = cont.resume(d)
                override fun onCreateFailure(e: String?) = cont.resumeWithException(IllegalStateException(e))
            }
            if (offer) pc.createOffer(obs, c) else pc.createAnswer(obs, c)
        }
        val munged = SessionDescription(sdp.type, SdpUtil.setOpusBitrate(sdp.description, settings.effectiveBitrate))
        setLocal(munged)
        // ICE 収集の完了を最大 3 秒待つ
        withTimeoutOrNull(3000) { gatherDone?.await() }
        return pc.localDescription?.description ?: munged.description
    }

    private suspend fun setLocal(d: SessionDescription) = suspendCancellableCoroutine<Unit> { cont ->
        pc!!.setLocalDescription(object : SdpObs() {
            override fun onSetSuccess() = cont.resume(Unit)
            override fun onSetFailure(e: String?) = cont.resumeWithException(IllegalStateException(e))
        }, d)
    }

    private suspend fun setRemote(type: SessionDescription.Type, sdp: String) = suspendCancellableCoroutine<Unit> { cont ->
        pc!!.setRemoteDescription(object : SdpObs() {
            override fun onSetSuccess() = cont.resume(Unit)
            override fun onSetFailure(e: String?) = cont.resumeWithException(IllegalStateException(e))
        }, SessionDescription(type, sdp))
    }

    private inner class Observer : PeerConnection.Observer {
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) gatherDone?.complete(Unit)
        }

        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
            scope.launch { onIce(s) }
        }

        override fun onSignalingChange(s: PeerConnection.SignalingState) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceCandidate(c: IceCandidate) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
        override fun onAddStream(s: MediaStream) {}
        override fun onRemoveStream(s: MediaStream) {}
        override fun onDataChannel(d: DataChannel) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
    }

    private fun onIce(s: PeerConnection.IceConnectionState) {
        Log.i("Call", "ice=$s")
        when (s) {
            PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                timeoutJob?.cancel()
                restartJob?.cancel()
                restartTries = 0
                when (val st = _state.value) {
                    is CallState.Connecting -> {
                        _state.value = CallState.Active(st.callId, System.currentTimeMillis())
                        listener?.invoke(CallEvent.Connected)
                    }
                    is CallState.Active -> if (st.reconnecting) {
                        _state.value = st.copy(reconnecting = false)
                        listener?.invoke(CallEvent.Reconnected)
                    }
                    else -> Unit
                }
            }
            PeerConnection.IceConnectionState.DISCONNECTED, PeerConnection.IceConnectionState.FAILED -> {
                val st = _state.value as? CallState.Active ?: run {
                    if (s == PeerConnection.IceConnectionState.FAILED && _state.value is CallState.Connecting) {
                        fail("ice_failed", "相手と接続できませんでした(通信経路なし)", EndReason.FAILED)
                    }
                    return
                }
                if (!st.reconnecting) {
                    _state.value = st.copy(reconnecting = true)
                    listener?.invoke(CallEvent.Reconnecting)
                }
                scheduleRestart(if (s == PeerConnection.IceConnectionState.FAILED) 0 else settings.reconnectIntervalSec * 1000L)
            }
            else -> Unit
        }
    }

    // ------------------------------------------------------------------ 自動再接続(ICE 再起動)
    private fun scheduleRestart(delayMs: Long) {
        if (!isCaller) return // 再起動の offer は発信側が出す
        if (restartJob?.isActive == true) return
        restartJob = scope.launch {
            delay(delayMs)
            val st = _state.value as? CallState.Active ?: return@launch
            if (!st.reconnecting) return@launch
            if (restartTries >= settings.reconnectMaxTries) {
                fail("reconnect_failed", "通話が切れました(再接続できません)", EndReason.FAILED)
                return@launch
            }
            restartTries++
            signaling.hold("call")
            if (!signaling.awaitOnline(10_000)) {
                restartJob = null
                scheduleRestart(settings.reconnectIntervalSec * 1000L)
                return@launch
            }
            runCatching {
                val sdp = createLocal(offer = true, iceRestart = true)
                signaling.send("call.restart", JSONObject().put("callId", st.callId).put("sdp", sdp).put("kind", "offer"))
            }
            restartJob = null
            // 応答が無ければ再試行
            scheduleRestart(settings.reconnectIntervalSec * 1000L + 5000L)
        }
    }

    private fun onRestart(d: JSONObject) {
        scope.launch {
            runCatching {
                if (d.optString("kind") == "offer") {
                    setRemote(SessionDescription.Type.OFFER, d.getString("sdp"))
                    val sdp = createLocal(offer = false, iceRestart = false)
                    signaling.send("call.restart", JSONObject().put("callId", currentCallId()).put("sdp", sdp).put("kind", "answer"))
                } else {
                    setRemote(SessionDescription.Type.ANSWER, d.getString("sdp"))
                }
            }.onFailure { Log.w("Call", "restart failed", it) }
        }
    }

    private fun watchNetwork() {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val changed = currentNetwork != null && currentNetwork != network
                currentNetwork = network
                if (changed) {
                    signaling.reconnectNow()
                    val st = _state.value as? CallState.Active ?: return
                    _state.value = st.copy(reconnecting = true)
                    scheduleRestart(500)
                }
            }

            override fun onLost(network: Network) {
                val st = _state.value as? CallState.Active ?: return
                val wasWifi = cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ?: true
                if (wasWifi && settings.wifiLossAction == "end") {
                    signaling.send("call.end", JSONObject().put("callId", st.callId))
                    logActive(st)
                    end(EndReason.NORMAL, notify = false)
                }
            }
        })
    }

    // ------------------------------------------------------------------ 音声経路
    private fun startAudio() {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        _speaker.value = settings.autoSpeaker || settings.speakerPreferred
        routeAudio()
        applyVolume()
    }

    private fun routeAudio() {
        if (Build.VERSION.SDK_INT >= 31) {
            val want = if (_speaker.value) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            audio.availableCommunicationDevices.firstOrNull { it.type == want }?.let { audio.setCommunicationDevice(it) }
        } else {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = _speaker.value
        }
    }

    private fun applyVolume() {
        val pct = if (_speaker.value) settings.speakerVolume else settings.earpieceVolume
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
        runCatching { audio.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (max * pct / 100).coerceIn(1, max), 0) }
    }

    private fun stopAudio() {
        if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice()
        audio.mode = AudioManager.MODE_NORMAL
    }

    // ------------------------------------------------------------------ 終了処理
    private fun startTimeout(callId: String, ms: Long, reason: EndReason) {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(ms)
            if (currentCallId() != callId || _state.value is CallState.Active) return@launch
            when (_state.value) {
                is CallState.Outgoing -> {
                    signaling.send("call.cancel", JSONObject().put("callId", callId), store = true, ttlSec = 60)
                    signaling.sendRaw(JSONObject().put("t", "ring.stop"))
                    store.addCall("out", "no_answer", 0)
                }
                is CallState.Incoming -> {
                    store.addCall("in", "missed", 0)
                    listener?.invoke(CallEvent.Missed)
                }
                else -> {
                    signaling.send("call.end", JSONObject().put("callId", callId))
                    store.addError("connect_timeout", "接続がタイムアウトしました")
                }
            }
            end(reason, notify = false)
        }
    }

    private fun fail(code: String, message: String, reason: EndReason) {
        store.addError(code, message)
        currentCallId()?.let { signaling.send("call.end", JSONObject().put("callId", it)) }
        (_state.value as? CallState.Active)?.let { logActive(it) }
            ?: store.addCall(if (isCaller) "out" else "in", "failed", 0)
        end(reason, notify = false)
    }

    private fun logActive(s: CallState.Active) {
        store.addCall(if (isCaller) "out" else "in", "answered", (System.currentTimeMillis() - s.startedAt) / 1000)
    }

    private fun end(reason: EndReason, @Suppress("UNUSED_PARAMETER") notify: Boolean) {
        timeoutJob?.cancel()
        restartJob?.cancel()
        restartTries = 0
        pendingOffer = null
        runCatching { pc?.dispose() }
        runCatching { source?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { adm?.release() }
        pc = null; source = null; track = null; factory = null; adm = null
        stopAudio()
        _muted.value = false
        _state.value = CallState.Ended(reason)
        signaling.release("call")
        listener?.invoke(CallEvent.Ended(reason))
        scope.launch {
            delay(2500)
            if (_state.value is CallState.Ended) _state.value = CallState.Idle
        }
    }
}

sealed class CallEvent {
    data object OutgoingStarted : CallEvent()
    data object PeerRinging : CallEvent()
    data class IncomingRing(val name: String) : CallEvent()
    data object Answered : CallEvent()
    data object Connected : CallEvent()
    data object Reconnecting : CallEvent()
    data object Reconnected : CallEvent()
    data object Missed : CallEvent()
    data class Ended(val reason: EndReason) : CallEvent()
}

private open class SdpObs : SdpObserver {
    override fun onCreateSuccess(d: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(e: String?) {}
    override fun onSetFailure(e: String?) {}
}

object SdpUtil {
    /** Opus の fmtp 行に最大平均ビットレートを設定する */
    fun setOpusBitrate(sdp: String, bps: Int): String {
        val pt = Regex("a=rtpmap:(\\d+) opus/48000", RegexOption.IGNORE_CASE).find(sdp)?.groupValues?.get(1) ?: return sdp
        val lines = sdp.split("\r\n").toMutableList()
        val i = lines.indexOfFirst { it.startsWith("a=fmtp:$pt ") }
        if (i < 0) return sdp
        val params = lines[i].substringAfter(" ").split(";").filterNot { it.startsWith("maxaveragebitrate=") }
        lines[i] = "a=fmtp:$pt " + (params + "maxaveragebitrate=$bps").joinToString(";")
        return lines.joinToString("\r\n")
    }
}
