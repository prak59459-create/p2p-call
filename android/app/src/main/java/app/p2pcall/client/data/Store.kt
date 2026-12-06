package app.p2pcall.client.data

import android.content.Context
import android.content.SharedPreferences
import app.p2pcall.client.crypto.Identity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

data class Pairing(
    val pairId: String,
    val serverUrl: String,
    val peerName: String,
    val peerSignPub: String,
    val key: ByteArray,
)

/** 端末内の保存領域。共有鍵は Keystore の AES 鍵で包んで保存する。 */
class Store(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("p2pcall", Context.MODE_PRIVATE)

    private val _pairing = MutableStateFlow(loadPairing())
    val pairing: StateFlow<Pairing?> = _pairing
    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<Settings> = _settings

    var myName: String
        get() = p.getString("myName", "") ?: ""
        set(v) = p.edit().putString("myName", v).apply()

    private fun loadPairing(): Pairing? {
        val id = p.getString("pairId", null) ?: return null
        val key = runCatching { Identity.unwrap(p.getString("key", "")!!) }.getOrNull() ?: return null
        return Pairing(id, p.getString("server", "")!!, p.getString("peerName", "")!!, p.getString("peerPub", "")!!, key)
    }

    fun savePairing(x: Pairing) {
        p.edit()
            .putString("pairId", x.pairId)
            .putString("server", x.serverUrl)
            .putString("peerName", x.peerName)
            .putString("peerPub", x.peerSignPub)
            .putString("key", Identity.wrap(x.key))
            .putLong("sendN", 0).putLong("recvN", 0)
            .apply()
        _pairing.value = x
    }

    fun replaceKey(newKey: ByteArray) {
        val cur = _pairing.value ?: return
        p.edit().putString("key", Identity.wrap(newKey)).apply()
        _pairing.value = cur.copy(key = newKey)
    }

    fun clearPairing() {
        p.edit().clear().apply()
        _pairing.value = null
        _settings.value = Settings.DEFAULT
    }

    /** 送信カウンタ(リプレイ対策) */
    @Synchronized
    fun nextSendN(): Long {
        val n = p.getLong("sendN", 0) + 1
        p.edit().putLong("sendN", n).commit()
        return n
    }

    /** 受信カウンタ。n が前回以下なら false(破棄) */
    @Synchronized
    fun acceptRecvN(n: Long): Boolean {
        if (n <= p.getLong("recvN", 0)) return false
        p.edit().putLong("recvN", n).commit()
        return true
    }

    private fun loadSettings(): Settings =
        p.getString("settings", null)?.let { runCatching { Settings(JSONObject(it)) }.getOrNull() } ?: Settings.DEFAULT

    fun saveSettings(s: Settings) {
        p.edit().putString("settings", s.json.toString()).apply()
        _settings.value = s
    }

    // ---- 履歴類(最新 50 件) ----
    private fun appendLog(name: String, item: JSONObject) {
        val a = runCatching { JSONArray(p.getString(name, "[]")) }.getOrDefault(JSONArray())
        a.put(item)
        while (a.length() > 50) a.remove(0)
        p.edit().putString(name, a.toString()).apply()
    }

    fun log(name: String): JSONArray = runCatching { JSONArray(p.getString(name, "[]")) }.getOrDefault(JSONArray())

    fun addCall(dir: String, result: String, durationSec: Long) = appendLog(
        "calls",
        JSONObject().put("at", System.currentTimeMillis()).put("dir", dir).put("result", result).put("durationSec", durationSec),
    )

    fun addAudit(version: Long, keys: List<String>) = appendLog(
        "audit",
        JSONObject().put("at", System.currentTimeMillis()).put("version", version).put("keys", JSONArray(keys)),
    )

    fun addError(code: String, message: String) = appendLog(
        "errors",
        JSONObject().put("at", System.currentTimeMillis()).put("code", code).put("message", message),
    )
}
