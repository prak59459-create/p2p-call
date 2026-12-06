package app.p2pcall.client.call

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import app.p2pcall.client.App
import app.p2pcall.client.R
import app.p2pcall.client.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 着信待ち・通話中にプロセスを保つ前面サービス。
 * 着信時は全画面通知(ロック画面でも着信画面を出す)、通話中は「通話中」通知を表示する。
 */
class CallService : Service() {
    private var job: Job? = null
    private var wakeJob: Job? = null
    private var micStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as App
        // 最初は必ず前面化する(startForegroundService の約束)
        startFg(waitingNotification(), withMic = false)
        if (intent?.action == ACTION_WAKE) {
            // 通知で起こされたが offer がまだ来ていない: 20 秒待って何も無ければ終わる
            wakeJob?.cancel()
            wakeJob = app.scope.launch {
                delay(20_000)
                if (app.calls.state.value is CallState.Idle) stopSelf()
            }
        }
        if (job == null) {
            job = app.scope.launch {
                app.calls.state.collect { s -> render(app, s) }
            }
        }
        return START_NOT_STICKY
    }

    private fun render(app: App, s: CallState) {
        val name = app.store.pairing.value?.peerName ?: ""
        when (s) {
            is CallState.Incoming -> {
                wakeJob?.cancel()
                startFg(incomingNotification(name.ifBlank { s.peerName }), withMic = false)
            }
            is CallState.Outgoing, is CallState.Connecting, is CallState.Active -> {
                wakeJob?.cancel()
                startFg(ongoingNotification(name, s), withMic = true)
            }
            is CallState.Ended -> Unit
            CallState.Idle -> if (wakeJob?.isActive != true) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun startFg(n: Notification, withMic: Boolean) {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        if (withMic || micStarted) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            micStarted = true
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, n, type)
        } catch (e: Exception) {
            // マイク種別は画面が前面に無いと拒否されることがある。その場合は電話種別だけで続ける
            micStarted = false
            ServiceCompat.startForeground(this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
        }
    }

    override fun onDestroy() {
        job?.cancel()
        wakeJob?.cancel()
        super.onDestroy()
    }

    private fun activityIntent(action: String?, code: Int): PendingIntent {
        val i = Intent(this, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(this, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun waitingNotification(): Notification =
        NotificationCompat.Builder(this, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle("接続しています")
            .setOngoing(true)
            .build()

    private fun incomingNotification(name: String): Notification {
        val caller = Person.Builder().setName(name.ifBlank { "家族" }).setImportant(true).build()
        return NotificationCompat.Builder(this, CH_INCOMING)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle("${name}さんから電話です")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setFullScreenIntent(activityIntent(MainActivity.ACTION_SHOW_INCOMING, 1), true)
            .setContentIntent(activityIntent(MainActivity.ACTION_SHOW_INCOMING, 1))
            .setStyle(
                NotificationCompat.CallStyle.forIncomingCall(
                    caller,
                    activityIntent(MainActivity.ACTION_DECLINE, 2),
                    // 応答は画面を開いてから行う(マイクを使うため)
                    activityIntent(MainActivity.ACTION_ANSWER, 3),
                ),
            )
            .build()
    }

    private fun ongoingNotification(name: String, s: CallState): Notification {
        val caller = Person.Builder().setName(name.ifBlank { "家族" }).build()
        val b = NotificationCompat.Builder(this, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(if (s is CallState.Active) "${name}さんと通話中" else "${name}さんに発信中")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(activityIntent(null, 4))
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(caller, activityIntent(MainActivity.ACTION_HANGUP, 5)))
        if (s is CallState.Active) b.setUsesChronometer(true).setWhen(s.startedAt)
        return b.build()
    }

    companion object {
        const val ACTION_WAKE = "app.p2pcall.WAKE"
        const val ACTION_SYNC = "app.p2pcall.SYNC"
        const val CH_INCOMING = "incoming"
        const val CH_ONGOING = "ongoing"
        const val CH_MISSED = "missed"
        private const val NOTIF_ID = 10

        fun notifyMissed(ctx: Context, name: String) {
            val i = PendingIntent.getActivity(
                ctx, 6, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
            )
            val n = NotificationCompat.Builder(ctx, CH_MISSED)
                .setSmallIcon(R.drawable.ic_call)
                .setContentTitle("不在着信")
                .setContentText("${name}さんから電話がありました")
                .setContentIntent(i)
                .setAutoCancel(true)
                .build()
            runCatching { ctx.getSystemService(NotificationManager::class.java).notify(11, n) }
        }
    }
}
