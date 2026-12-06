package app.p2pcall.client.remote

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import app.p2pcall.client.BuildConfig
import app.p2pcall.client.call.CallManager
import app.p2pcall.client.crypto.Crypto
import app.p2pcall.client.crypto.Identity
import app.p2pcall.client.data.Settings
import app.p2pcall.client.data.Store
import app.p2pcall.client.data.changedKeys
import app.p2pcall.client.net.PeerMessage
import app.p2pcall.client.net.Signaling
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

/** iPhone からの遠隔設定・状態確認・鍵更新を処理する(docs/PROTOCOL.md 4〜6章) */
class RemoteHandler(
    private val ctx: Context,
    private val store: Store,
    private val signaling: Signaling,
    private val calls: CallManager,
    scope: CoroutineScope,
    private val onUnpaired: () -> Unit,
) {
    init {
        scope.launch { signaling.messages.collect { onMessage(it) } }
        scope.launch {
            signaling.events.collect { e ->
                when (e.optString("t")) {
                    "auth.ok" -> sendStatus() // 接続のたびに状態を知らせる
                    "unpaired" -> onUnpaired()
                }
            }
        }
    }

    private fun onMessage(m: PeerMessage) {
        when (m.type) {
            "settings.update" -> applySettings(m.data)
            "status.request" -> sendStatus()
            "key.rotate" -> {
                val newKey = Crypto.unb64u(m.data.getString("newKey"))
                if (newKey.size != 32) return
                store.replaceKey(newKey)
                signaling.send("key.rotated", JSONObject().put("id", m.data.optString("id")), store = true)
            }
        }
    }

    fun applySettings(doc: JSONObject) {
        val cur = store.settings.value
        val newVersion = doc.optLong("version")
        val results = JSONObject()
        if (newVersion <= cur.version) {
            // 古い設定・重複は無視(上書きしない)
            signaling.send("settings.result", JSONObject().put("version", cur.version).put("stale", true).put("results", results), store = true)
            return
        }
        val keys = changedKeys(cur.json, doc)
        if (!cur.remoteManagementAllowed) {
            keys.forEach { results.put(it, "denied") }
            signaling.send("settings.result", JSONObject().put("version", cur.version).put("results", results), store = true)
            return
        }
        // 遠隔管理の停止は端末側からしか戻せないようにするため、ここで true→false だけ受け付ける
        val merged = JSONObject(doc.toString())
        val sec = merged.optJSONObject("security") ?: JSONObject().also { merged.put("security", it) }
        if (!cur.remoteManagementAllowed) sec.put("remoteManagementAllowed", false)

        for (k in keys) results.put(k, Settings.APPLY_MODE[k] ?: "unsupported")
        store.saveSettings(Settings(merged))
        store.addAudit(newVersion, keys)
        calls.applyLiveSettings()
        signaling.send("settings.result", JSONObject().put("version", newVersion).put("results", results), store = true)
    }

    fun sendStatus() {
        signaling.send("status.report", collectStatus(), store = true)
    }

    fun collectStatus(): JSONObject {
        val bat = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bat?.let { it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / it.getIntExtra(BatteryManager.EXTRA_SCALE, 100) } ?: -1
        val charging = bat?.getIntExtra(BatteryManager.EXTRA_STATUS, -1).let {
            it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL
        }
        val pm = ctx.getSystemService(PowerManager::class.java)
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val net = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
        val bt = runCatching { ctx.getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true }.getOrDefault(false)
        fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val fsi = if (Build.VERSION.SDK_INT >= 34) nm.canUseFullScreenIntent() else true
        return JSONObject()
            .put("at", System.currentTimeMillis())
            .put("battery", JSONObject().put("level", level).put("charging", charging))
            .put("batteryOptimizationIgnored", pm.isIgnoringBatteryOptimizations(ctx.packageName))
            .put("network", net)
            .put("bluetoothOn", bt)
            .put(
                "permissions",
                JSONObject()
                    .put("microphone", granted(Manifest.permission.RECORD_AUDIO))
                    .put("notifications", nm.areNotificationsEnabled())
                    .put("fullScreenIntent", fsi),
            )
            .put("pushConfigured", PushSetup.isAvailable(ctx))
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("osVersion", Build.VERSION.RELEASE)
            .put("settingsVersion", store.settings.value.version)
            .put("deviceId", Identity.deviceId())
            .put("audit", store.log("audit"))
            .put("errors", store.log("errors"))
            .put("calls", store.log("calls"))
    }
}
