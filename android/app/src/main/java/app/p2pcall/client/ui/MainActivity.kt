package app.p2pcall.client.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.p2pcall.client.App
import app.p2pcall.client.call.CallState
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val app get() = application as App
    private var pendingAction: String? = null

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        pendingAction?.let { runAction(it) }
        pendingAction = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AppScreen(app = app, onCall = { requestAndRun(ACTION_CALL) }, onAnswer = { requestAndRun(ACTION_ANSWER) }) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.calls.state.collect { applyWindowFlags(it) }
            }
        }
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent?) {
        when (val a = i?.action) {
            ACTION_CALL, ACTION_ANSWER -> requestAndRun(a)
            ACTION_DECLINE -> app.calls.reject()
            ACTION_HANGUP -> app.calls.hangUp()
        }
        i?.action = null
    }

    /** マイク権限などが無ければ先に許可を求める */
    private fun requestAndRun(action: String) {
        val need = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) runAction(action) else {
            pendingAction = action
            permLauncher.launch(need.toTypedArray())
        }
    }

    private fun runAction(action: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            app.store.addError("no_mic_permission", "マイクの使用が許可されていません")
            return
        }
        when (action) {
            ACTION_CALL -> {
                // 「発信確認」が ON なら確認画面を出す(ウィジェットからも同じ)
                if (app.store.settings.value.confirmBeforeCall) confirmRequested.value = true
                else app.calls.call()
            }
            ACTION_ANSWER -> app.calls.answer()
        }
    }

    private fun applyWindowFlags(s: CallState) {
        val settings = app.store.settings.value
        val inCall = s is CallState.Incoming || s is CallState.Outgoing || s is CallState.Connecting || s is CallState.Active
        setShowWhenLocked(inCall)
        setTurnScreenOn(s is CallState.Incoming && settings.screenOnIncoming)
        if (inCall && settings.keepScreenOnInCall) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (s is CallState.Idle && settings.afterCallAction == "close" && wasInCall) moveTaskToBack(true)
        wasInCall = inCall || (wasInCall && s is CallState.Ended)
    }

    private var wasInCall = false

    companion object {
        const val ACTION_CALL = "app.p2pcall.CALL"
        const val ACTION_ANSWER = "app.p2pcall.ANSWER"
        const val ACTION_DECLINE = "app.p2pcall.DECLINE"
        const val ACTION_HANGUP = "app.p2pcall.HANGUP"
        const val ACTION_SHOW_INCOMING = "app.p2pcall.SHOW_INCOMING"
        val confirmRequested = androidx.compose.runtime.mutableStateOf(false)
    }
}
