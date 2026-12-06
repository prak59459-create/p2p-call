package app.p2pcall.client.remote

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging

/** FCM(google-services.json を入れてビルドした時だけ有効) */
object PushSetup {
    fun isAvailable(ctx: Context): Boolean = FirebaseApp.getApps(ctx).isNotEmpty()

    fun fetchToken(ctx: Context, onToken: (String) -> Unit) {
        if (!isAvailable(ctx)) return
        FirebaseMessaging.getInstance().token.addOnSuccessListener { onToken(it) }
    }
}
