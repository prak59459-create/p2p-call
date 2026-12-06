package app.p2pcall.client

import android.os.Bundle
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.p2pcall.client.call.CallState
import app.p2pcall.client.crypto.Crypto
import app.p2pcall.client.crypto.Identity
import app.p2pcall.client.data.Pairing
import app.p2pcall.client.net.LinkState
import app.p2pcall.client.ui.MainActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * エミュレータ上の本物のアプリと、ホスト側のテスト用相手(e2e/peer.mjs)の間で実際に通話する。
 * Bluetooth ペアリングの代わりに peer.mjs の /pair でペア情報を受け取る(BLE はエミュレータで試せない)。
 * 実行: adb shell am instrument -w -e pairUrl http://10.0.2.2:8800 app.p2pcall.client.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class CallE2ETest {
    private val app = ApplicationProvider.getApplicationContext<App>()
    private val http = OkHttpClient()
    private val json = "application/json".toMediaType()

    private fun post(url: String, body: JSONObject): JSONObject {
        val res = http.newCall(Request.Builder().url(url).post(body.toString().toRequestBody(json)).build()).execute()
        res.use {
            val text = it.body?.string().orEmpty()
            check(it.isSuccessful) { "POST $url -> ${it.code} $text" }
            return JSONObject(text)
        }
    }

    private suspend fun until(what: String, ms: Long, cond: () -> Boolean) {
        withTimeout(ms) { while (!withContext(Dispatchers.Main) { cond() }) delay(200) }
        Log.i(TAG, "OK: $what")
    }

    private suspend fun stats(): Map<String, Long> = withContext(Dispatchers.Main) {
        val d = CompletableDeferred<Map<String, Long>>()
        app.calls.statsSnapshot { d.complete(it) }
        d
    }.await()

    private fun report(label: String, s: Map<String, Long>) {
        Log.i(TAG, "STATS $label $s")
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stats_$label", s.toString()) })
    }

    @Test
    fun callBothWays() = runBlocking {
        val pairUrl = InstrumentationRegistry.getArguments().getString("pairUrl") ?: "http://10.0.2.2:8800"

        // ---- ペアリングの代わり
        val p = withContext(Dispatchers.IO) { post("$pairUrl/pair", JSONObject().put("pub", Identity.signPub()).put("role", "client")) }
        val pairId = p.getString("pairId")
        val server = p.getString("server")
        val peerPub = p.getString("peerSignPub")
        withContext(Dispatchers.IO) {
            post(
                "$server/api/register",
                JSONObject().put("pairId", pairId).put("role", "client").put("signPub", Identity.signPub())
                    .put("peerSignPub", peerPub).put("sig", Identity.sign("p2pcall-register:$pairId:client:$peerPub")),
            )
        }
        withContext(Dispatchers.Main) {
            app.store.myName = "エミュレータ"
            app.store.savePairing(Pairing(pairId, server, p.getString("peerName"), peerPub, Crypto.unb64u(p.getString("key"))))
        }
        // 画面を前面に出す(マイク使用のため)。ActivityScenario は singleTask と相性が悪いので通常の起動を使う
        app.startActivity(android.content.Intent(app, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        until("signaling online", 30_000) { app.signaling.state.value == LinkState.ONLINE }

        // ---- A: アプリから発信
        withContext(Dispatchers.Main) { app.calls.call() }
        until("A active", 60_000) { app.calls.state.value is CallState.Active }
        delay(6_000)
        val a = stats()
        report("A", a)
        until("A ended", 30_000) { app.calls.state.value !is CallState.Active }
        until("A idle", 15_000) { app.calls.state.value is CallState.Idle }

        // ---- B: 相手から着信して応答
        until("B incoming", 90_000) { app.calls.state.value is CallState.Incoming }
        withContext(Dispatchers.Main) { app.calls.answer() }
        until("B active", 60_000) { app.calls.state.value is CallState.Active }
        delay(6_000)
        val b = stats()
        report("B", b)
        until("B ended", 30_000) { app.calls.state.value !is CallState.Active }

        for ((label, s) in listOf("A" to a, "B" to b)) {
            assertTrue("$label: 相手からの音声を受信していない $s", (s["packetsReceived"] ?: 0) > 50)
            assertTrue("$label: 音声を送信していない $s", (s["packetsSent"] ?: 0) > 50)
        }
    }

    companion object {
        const val TAG = "P2PCALL_E2E"
    }
}
