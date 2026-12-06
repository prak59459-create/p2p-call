package app.p2pcall.client.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.p2pcall.client.App
import app.p2pcall.client.call.CallState
import app.p2pcall.client.call.EndReason
import app.p2pcall.client.net.LinkState
import app.p2pcall.client.pairing.BlePairing
import app.p2pcall.client.pairing.PairState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// 高コントラスト・大きな文字(計画書 4章)
private val Green = Color(0xFF0B7A2E)
private val Red = Color(0xFFC62828)
private val Ink = Color(0xFF111111)
private val Paper = Color(0xFFFFFFFF)
private val Muted = Color(0xFF444444)

@Composable
fun AppScreen(app: App, onCall: () -> Unit, onAnswer: () -> Unit) {
    MaterialTheme(colorScheme = lightColorScheme(primary = Green, background = Paper, surface = Paper, onSurface = Ink)) {
        Surface(Modifier.fillMaxSize(), color = Paper) {
            val pairing by app.store.pairing.collectAsState()
            val call by app.calls.state.collectAsState()
            when {
                pairing == null -> SetupScreen(app)
                call is CallState.Incoming -> IncomingScreen(app, call as CallState.Incoming, onAnswer)
                call is CallState.Outgoing || call is CallState.Connecting || call is CallState.Active -> InCallScreen(app, call)
                call is CallState.Ended -> EndedScreen((call as CallState.Ended).reason)
                else -> HomeScreen(app, onCall)
            }
            if (MainActivity.confirmRequested.value) ConfirmCall(app)
        }
    }
}

@Composable
private fun BigButton(text: String, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().height(120.dp).semantics { contentDescription = text },
        shape = RoundedCornerShape(28.dp),
        colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = Color.White),
    ) { Text(text, fontSize = 36.sp, fontWeight = FontWeight.Bold) }
}

@Composable
private fun Avatar(name: String, size: Int = 160) {
    Box(
        Modifier.size(size.dp).background(Color(0xFFDDE8DD), CircleShape),
        contentAlignment = Alignment.Center,
    ) { Text(name.take(1).ifBlank { "?" }, fontSize = (size / 2).sp, fontWeight = FontWeight.Bold, color = Ink) }
}

@Composable
private fun Title(text: String) = Text(text, fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Ink, textAlign = TextAlign.Center)

@Composable
private fun Body(text: String, color: Color = Muted) = Text(text, fontSize = 24.sp, color = color, textAlign = TextAlign.Center)

// ------------------------------------------------------------------ ホーム
@Composable
private fun HomeScreen(app: App, onCall: () -> Unit) {
    val pairing by app.store.pairing.collectAsState()
    val link by app.signaling.state.collectAsState()
    val peerOnline by app.signaling.peerOnline.collectAsState()
    val settings by app.store.settings.collectAsState()
    val name = pairing?.peerName.orEmpty()
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(24.dp))
            Avatar(name)
            Spacer(Modifier.height(16.dp))
            Title("${name}さん")
            Spacer(Modifier.height(12.dp))
            Body(
                when (link) {
                    LinkState.ONLINE -> if (peerOnline) "● 相手はアプリを開いています" else "● インターネット接続 良好"
                    LinkState.CONNECTING -> "… 接続しています"
                    LinkState.OFFLINE -> "× インターネットにつながっていません"
                },
                if (link == LinkState.OFFLINE) Red else Green,
            )
        }
        if (settings.suspended) {
            Body("この電話は現在 利用停止中です", Red)
        } else {
            BigButton("電話をかける", Green) {
                app.feedback.click()
                onCall()
            }
        }
        Checklist(app)
    }
}

/** OS 権限が足りない時だけ表示する案内(iPhone からは変えられない項目) */
@Composable
private fun Checklist(app: App) {
    val ctx = LocalContext.current
    val pm = ctx.getSystemService(PowerManager::class.java)
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) { while (true) { delay(3000); tick++ } }
    val batteryOk = remember(tick) { pm.isIgnoringBatteryOptimizations(ctx.packageName) }
    if (!batteryOk) {
        TextButton(onClick = {
            ctx.startActivity(
                Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")),
            )
        }) { Text("着信を確実に受けるため、ここを押して「許可」を選んでください", fontSize = 18.sp, color = Red) }
    } else Spacer(Modifier.height(8.dp))
}

@Composable
private fun ConfirmCall(app: App) {
    val name = app.store.pairing.value?.peerName.orEmpty()
    Column(
        Modifier.fillMaxSize().background(Paper).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly,
    ) {
        Title("${name}さんに\n電話をかけますか？")
        BigButton("かける", Green) {
            MainActivity.confirmRequested.value = false
            app.feedback.click()
            app.calls.call()
        }
        BigButton("やめる", Muted) {
            MainActivity.confirmRequested.value = false
            app.feedback.click()
        }
    }
}

// ------------------------------------------------------------------ 着信
@Composable
private fun IncomingScreen(app: App, s: CallState.Incoming, onAnswer: () -> Unit) {
    val settings by app.store.settings.collectAsState()
    val name = s.peerName.ifBlank { app.store.pairing.value?.peerName.orEmpty() }
    var left by remember(s.callId) { mutableStateOf(settings.autoAnswerDelaySec) }
    LaunchedEffect(s.callId) {
        app.feedback.say("${name}さんから電話です")
        if (settings.autoAnswer) {
            while (left > 0) { delay(1000); left-- }
            onAnswer()
        }
    }
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(32.dp))
            Avatar(name)
            Spacer(Modifier.height(16.dp))
            Title("${name}さんから\n電話です")
            if (settings.autoAnswer) Body("あと ${left} 秒で自動的に出ます")
        }
        Column {
            BigButton("出る", Green) { app.feedback.click(); onAnswer() }
            Spacer(Modifier.height(32.dp))
            // 押し間違い防止のため、出る/出ないの間を大きく空ける
            BigButton("出ない", Red, Modifier.height(96.dp)) { app.feedback.click(); app.calls.reject() }
        }
    }
}

// ------------------------------------------------------------------ 発信中・通話中
@Composable
private fun InCallScreen(app: App, s: CallState) {
    val name = app.store.pairing.value?.peerName.orEmpty()
    val muted by app.calls.muted.collectAsState()
    val speaker by app.calls.speaker.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
    val status = when (s) {
        is CallState.Outgoing -> if (s.ringing) "呼び出しています…" else "電話をかけています…"
        is CallState.Connecting -> "つないでいます…"
        is CallState.Active -> if (s.reconnecting) "電波が弱いため つなぎなおしています…" else {
            val sec = (now - s.startedAt) / 1000
            "通話中  %d:%02d".format(sec / 60, sec % 60)
        }
        else -> ""
    }
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(24.dp))
            Avatar(name, 120)
            Spacer(Modifier.height(12.dp))
            Title("${name}さん")
            Spacer(Modifier.height(8.dp))
            Body(status, if (s is CallState.Active && s.reconnecting) Red else Muted)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            ToggleButton(if (speaker) "スピーカー\nON" else "スピーカー\nOFF", speaker, Modifier.weight(1f)) {
                app.feedback.click(); app.calls.setSpeaker(!speaker)
            }
            ToggleButton(if (muted) "マイク\nOFF" else "マイク\nON", !muted, Modifier.weight(1f)) {
                app.feedback.click(); app.calls.setMuted(!muted)
            }
        }
        BigButton("電話を切る", Red) { app.feedback.click(); app.calls.hangUp() }
    }
}

@Composable
private fun ToggleButton(text: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier.height(110.dp),
        shape = RoundedCornerShape(24.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (on) Color(0xFF1F4FA0) else Color(0xFFBBBBBB),
            contentColor = if (on) Color.White else Ink,
        ),
    ) { Text(text, fontSize = 24.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center) }
}

@Composable
private fun EndedScreen(reason: EndReason) {
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Title(
            when (reason) {
                EndReason.NORMAL, EndReason.CANCELLED -> "電話が終わりました"
                EndReason.REJECTED, EndReason.BUSY, EndReason.DND -> "相手は今 電話に出られません"
                EndReason.NO_ANSWER -> "相手が出ませんでした"
                EndReason.OFFLINE -> "インターネットに\nつながっていません"
                EndReason.SUSPENDED -> "この電話は今 使えません"
                EndReason.FAILED -> "つながりませんでした\nもう一度かけてください"
            },
        )
    }
}

// ------------------------------------------------------------------ 初回設定(ペアリング)
@Composable
private fun SetupScreen(app: App) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(app.store.myName) }
    var pairing by remember { mutableStateOf<BlePairing?>(null) }
    val perms = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.filterKeys { it.startsWith("android.permission.BLUETOOTH") }.values.all { it }) {
            app.store.myName = name
            pairing = BlePairing(ctx, name).also { it.start() }
        }
    }
    Column(
        Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        val p = pairing
        val st = p?.state?.collectAsState()?.value ?: PairState.Idle
        when (st) {
            PairState.Idle -> {
                Title("はじめての設定")
                Body("iPhone を近くに置いて、iPhone のアプリで「端末を追加」を開いてください")
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("あなたのお名前", fontSize = 20.sp) },
                    textStyle = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.fillMaxWidth(),
                )
                BigButton("iPhone とつなぐ", Green) { launcher.launch(perms) }
            }
            PairState.Advertising -> {
                Title("iPhone を探しています…")
                Body("iPhone のアプリで「端末を追加」を押してください")
            }
            is PairState.Confirm -> {
                Title("iPhone に出ている番号と\n同じですか？")
                Text(st.code.chunked(3).joinToString(" "), fontSize = 64.sp, fontWeight = FontWeight.Bold, color = Ink)
                Body("相手: ${st.peerName}")
                BigButton("同じ", Green) {
                    scope.launch {
                        val result = p!!.confirm()
                        if (result != null) {
                            app.store.savePairing(result)
                            app.signaling.hold("foreground")
                        }
                    }
                }
                BigButton("違う", Red) { p!!.reject() }
            }
            PairState.Registering -> Title("登録しています…")
            PairState.Done -> Title("登録できました")
            is PairState.Error -> {
                Title("うまくいきませんでした")
                Body(st.message, Red)
                BigButton("やりなおす", Green) { pairing = null }
            }
        }
    }
}
