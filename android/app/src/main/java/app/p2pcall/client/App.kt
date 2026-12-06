package app.p2pcall.client

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.p2pcall.client.call.CallEvent
import app.p2pcall.client.call.CallManager
import app.p2pcall.client.call.CallService
import app.p2pcall.client.call.EndReason
import app.p2pcall.client.call.Feedback
import app.p2pcall.client.crypto.Identity
import app.p2pcall.client.data.Store
import app.p2pcall.client.net.Signaling
import app.p2pcall.client.remote.PushSetup
import app.p2pcall.client.remote.RemoteHandler
import app.p2pcall.client.widget.CallWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    lateinit var store: Store
    lateinit var signaling: Signaling
    lateinit var calls: CallManager
    lateinit var remote: RemoteHandler
    lateinit var feedback: Feedback

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        signaling = Signaling(store, scope)
        calls = CallManager(this, store, signaling, scope)
        feedback = Feedback(this, store)
        remote = RemoteHandler(this, store, signaling, calls, scope) { unpairLocal() }
        createChannels()
        calls.listener = ::onCallEvent

        // アプリが前面にある間はサーバーにつないでおく
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = signaling.hold("foreground")
            override fun onStop(owner: LifecycleOwner) = signaling.release("foreground")
        })
        // 接続できたら通知用トークンを登録
        scope.launch {
            signaling.events.collect { e ->
                if (e.optString("t") == "auth.ok") PushSetup.fetchToken(this@App) { registerPushToken(it) }
            }
        }
        scope.launch { store.pairing.collectLatest { CallWidget.updateAll(this@App) } }
    }

    fun registerPushToken(token: String) {
        signaling.sendRaw(JSONObject().put("t", "push.register").put("kind", "fcm").put("token", token))
    }

    /** FCM で着信を知らされた: 前面サービスを起動して接続し、保存されている offer を受け取る */
    fun wakeForCall() {
        signaling.holdFor("push", 60_000)
        ContextCompat.startForegroundService(this, Intent(this, CallService::class.java).setAction(CallService.ACTION_WAKE))
    }

    private fun onCallEvent(e: CallEvent) {
        val name = store.pairing.value?.peerName ?: ""
        when (e) {
            is CallEvent.IncomingRing -> {
                ContextCompat.startForegroundService(this, Intent(this, CallService::class.java).setAction(CallService.ACTION_SYNC))
                feedback.startRinging()
            }
            CallEvent.OutgoingStarted -> {
                ContextCompat.startForegroundService(this, Intent(this, CallService::class.java).setAction(CallService.ACTION_SYNC))
                feedback.say("${name}さんに電話をかけています")
            }
            CallEvent.Answered -> feedback.stopRinging()
            CallEvent.Connected -> feedback.say("つながりました")
            CallEvent.Reconnecting -> feedback.say("電波が弱くなっています。つなぎなおしています")
            CallEvent.Reconnected -> feedback.say("つながりました")
            CallEvent.Missed -> {
                feedback.stopRinging()
                if (store.settings.value.missedCallNotify) CallService.notifyMissed(this, name)
            }
            CallEvent.PeerRinging -> Unit
            is CallEvent.Ended -> {
                feedback.stopRinging()
                feedback.say(
                    when (e.reason) {
                        EndReason.NORMAL -> "電話が終わりました"
                        EndReason.REJECTED, EndReason.BUSY, EndReason.DND -> "相手は今、電話に出られません"
                        EndReason.NO_ANSWER -> "相手が出ませんでした"
                        EndReason.OFFLINE -> "インターネットにつながっていません"
                        EndReason.SUSPENDED -> "この電話は今、使えません"
                        EndReason.CANCELLED -> ""
                        EndReason.FAILED -> "つながりませんでした"
                    },
                )
                remote.sendStatus()
            }
        }
    }

    fun unpairLocal() {
        store.clearPairing()
        Identity.resetSignKey()
        signaling.release("foreground")
        CallWidget.updateAll(this)
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CallService.CH_INCOMING, "着信", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // 着信音はアプリが鳴らす(音量を設定で変えるため)
                enableVibration(false)
            },
        )
        nm.createNotificationChannel(NotificationChannel(CallService.CH_ONGOING, "通話中", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CallService.CH_MISSED, "不在着信", NotificationManager.IMPORTANCE_DEFAULT))
    }
}
