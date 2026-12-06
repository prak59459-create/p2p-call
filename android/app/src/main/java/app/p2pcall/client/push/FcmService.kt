package app.p2pcall.client.push

import app.p2pcall.client.App
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * サーバーからの高優先度データメッセージ。中身は {"type":"call"|"wake"} だけで、
 * 実際の着信情報はシグナリングサーバーに接続して受け取る。
 */
class FcmService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val app = application as App
        when (message.data["type"]) {
            "call" -> app.wakeForCall()
            else -> app.signaling.holdFor("push", 30_000)
        }
    }

    override fun onNewToken(token: String) {
        (application as App).registerPushToken(token)
    }
}
