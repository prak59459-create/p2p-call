package app.p2pcall.client.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import app.p2pcall.client.data.Store
import java.util.Locale

/** 着信音・振動・操作音・音声案内 */
class Feedback(private val ctx: Context, private val store: Store) {
    private var ringtone: Ringtone? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val vibrator: Vibrator = ctx.getSystemService(VibratorManager::class.java).defaultVibrator
    private val tone = runCatching { ToneGenerator(AudioManager.STREAM_SYSTEM, 80) }.getOrNull()

    init {
        tts = TextToSpeech(ctx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.JAPANESE
                tts?.setSpeechRate(0.9f)
                ttsReady = true
            }
        }
    }

    fun startRinging() {
        val s = store.settings.value
        stopRinging()
        val uri = if (s.ringtone == "default" || s.ringtone.isBlank()) {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        } else android.net.Uri.parse(s.ringtone)
        ringtone = RingtoneManager.getRingtone(ctx, uri)?.apply {
            audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            isLooping = true
            volume = s.ringVolume / 100f
            play()
        }
        if (s.vibrate) {
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 600), 0))
        }
    }

    fun stopRinging() {
        ringtone?.stop()
        ringtone = null
        vibrator.cancel()
    }

    /** ボタン操作音と短い振動 */
    fun click() {
        tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 80)
        vibrator.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    fun say(text: String) {
        if (!ttsReady || text.isBlank()) return
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "p2pcall")
    }
}
