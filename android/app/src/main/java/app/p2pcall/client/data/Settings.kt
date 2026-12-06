package app.p2pcall.client.data

import org.json.JSONArray
import org.json.JSONObject

/** 設定ドキュメント(docs/PROTOCOL.md 5章)。iPhone から届いた JSON をそのまま保持し、型付きで読む。 */
class Settings(val json: JSONObject) {
    val version: Long get() = json.optLong("version", 0)
    private fun sec(name: String): JSONObject = json.optJSONObject(name) ?: JSONObject()

    // A. オーディオ
    val opusMaxBitrate get() = sec("audio").optInt("opusMaxBitrate", 32000)
    val noiseSuppression get() = sec("audio").optBoolean("noiseSuppression", true)
    val echoCancellation get() = sec("audio").optBoolean("echoCancellation", true)
    val autoGainControl get() = sec("audio").optBoolean("autoGainControl", true)
    val speakerVolume get() = sec("audio").optInt("speakerVolume", 80)
    val earpieceVolume get() = sec("audio").optInt("earpieceVolume", 80)

    // B. 着信・発信
    val ringtone get() = sec("incoming").optString("ringtone", "default")
    val ringVolume get() = sec("incoming").optInt("ringVolume", 80)
    val vibrate get() = sec("incoming").optBoolean("vibrate", true)
    val autoAnswer get() = sec("incoming").optBoolean("autoAnswer", false)
    val autoAnswerDelaySec get() = sec("incoming").optInt("autoAnswerDelaySec", 10)
    val autoSpeaker get() = sec("incoming").optBoolean("autoSpeaker", true)
    val missedCallNotify get() = sec("incoming").optBoolean("missedCallNotify", true)
    val rejectAll get() = sec("incoming").optBoolean("rejectAll", false)
    val dndEnabled get() = sec("incoming").optBoolean("dndEnabled", false)
    val dndStart get() = sec("incoming").optString("dndStart", "22:00")
    val dndEnd get() = sec("incoming").optString("dndEnd", "07:00")
    val confirmBeforeCall get() = sec("incoming").optBoolean("confirmBeforeCall", false)
    val afterCallAction get() = sec("incoming").optString("afterCallAction", "home")

    // C. 通信
    val stunUrls: List<String>
        get() {
            val a = sec("network").optJSONArray("stunUrls") ?: JSONArray().put("stun:stun.cloudflare.com:3478")
            return (0 until a.length()).map { a.getString(it) }
        }
    val turnEnabled get() = sec("network").optBoolean("turnEnabled", true)
    val forceRelay get() = sec("network").optBoolean("forceRelay", false)
    val p2pFirst get() = sec("network").optBoolean("p2pFirst", true)
    val jitterBufferMaxPackets get() = sec("network").optInt("jitterBufferMaxPackets", 50)
    val connectTimeoutSec get() = sec("network").optInt("connectTimeoutSec", 30)
    val reconnectIntervalSec get() = sec("network").optInt("reconnectIntervalSec", 3)
    val reconnectMaxTries get() = sec("network").optInt("reconnectMaxTries", 5)
    val dataSaver get() = sec("network").optBoolean("dataSaver", false)

    // D. Android 動作
    val screenOnIncoming get() = sec("device").optBoolean("screenOnIncoming", true)
    val keepScreenOnInCall get() = sec("device").optBoolean("keepScreenOnInCall", true)
    val speakerPreferred get() = sec("device").optBoolean("speakerPreferred", true)
    val wifiLossAction get() = sec("device").optString("wifiLossAction", "switch")

    // E. セキュリティ
    val remoteManagementAllowed get() = sec("security").optBoolean("remoteManagementAllowed", true)
    val suspended get() = sec("security").optBoolean("suspended", false)

    /** 実際に使う音声ビットレート(低通信量モードでは 12kbps に抑える) */
    val effectiveBitrate get() = if (dataSaver) minOf(opusMaxBitrate, 12000) else opusMaxBitrate

    companion object {
        val DEFAULT = Settings(JSONObject().put("version", 0))

        /** 各キーの反映区分。ここに無いキーは unsupported。 */
        val APPLY_MODE: Map<String, String> = mapOf(
            "audio.preset" to "applied",
            "audio.opusMaxBitrate" to "next_call",
            "audio.noiseSuppression" to "next_call",
            "audio.echoCancellation" to "next_call",
            "audio.autoGainControl" to "next_call",
            "audio.speakerVolume" to "applied",
            "audio.earpieceVolume" to "applied",
            "audio.codec" to "next_call",
            "incoming.ringtone" to "applied",
            "incoming.ringVolume" to "applied",
            "incoming.vibrate" to "applied",
            "incoming.autoAnswer" to "applied",
            "incoming.autoAnswerDelaySec" to "applied",
            "incoming.autoSpeaker" to "next_call",
            "incoming.missedCallNotify" to "applied",
            "incoming.rejectAll" to "applied",
            "incoming.dndEnabled" to "applied",
            "incoming.dndStart" to "applied",
            "incoming.dndEnd" to "applied",
            "incoming.confirmBeforeCall" to "applied",
            "incoming.afterCallAction" to "applied",
            "network.p2pFirst" to "next_call",
            "network.stunUrls" to "next_call",
            "network.turnEnabled" to "next_call",
            "network.forceRelay" to "next_call",
            "network.jitterBufferMaxPackets" to "next_call",
            "network.connectTimeoutSec" to "next_call",
            "network.reconnectIntervalSec" to "applied",
            "network.reconnectMaxTries" to "applied",
            "network.dataSaver" to "next_call",
            "device.screenOnIncoming" to "applied",
            "device.keepScreenOnInCall" to "applied",
            "device.speakerPreferred" to "next_call",
            "device.wifiLossAction" to "applied",
            "security.remoteManagementAllowed" to "applied",
            "security.suspended" to "applied",
        )
        // audio.micSensitivity: Android の WebRTC にはマイク感度を直接変える API が無いため unsupported を返す
    }
}

/** 2つの設定を比べ、変わったキー("section.key")を返す */
fun changedKeys(old: JSONObject, new: JSONObject): List<String> {
    val out = mutableListOf<String>()
    for (section in new.keys()) {
        val n = new.optJSONObject(section) ?: continue
        val o = old.optJSONObject(section) ?: JSONObject()
        for (k in n.keys()) {
            if (o.opt(k)?.toString() != n.opt(k)?.toString()) out += "$section.$k"
        }
    }
    return out
}
