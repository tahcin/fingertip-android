// On-device speech (Android TextToSpeech) and haptics.
package tech.tahcin.fingertip.core

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import java.util.Locale

class Speaker(context: Context) {
    @Volatile private var ready = false
    private var pending: String? = null
    private var n = 0

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
            ready = true
            configure()
            pending?.let { speak(it) }
            pending = null
        }
    }

    private fun configure() {
        val loc = Locale.getDefault()
        val ok = tts.isLanguageAvailable(loc) >= TextToSpeech.LANG_AVAILABLE
        tts.language = if (ok && loc.language == "en") loc else Locale.US
        // Prefer an offline voice so speech works with no network.
        tts.voices?.filter { it.locale.language == "en" && !it.isNetworkConnectionRequired }
            ?.minByOrNull { (if (it.locale == tts.voice?.locale) 0 else 1) + it.latency }
            ?.let { tts.voice = it }
        tts.setSpeechRate(1.1f)
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
    }

    fun speak(text: String, interrupt: Boolean = true) {
        if (text.isBlank()) return
        if (!ready) {
            pending = text
            return
        }
        tts.speak(text, if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "u${n++}")
    }

    val isSpeaking get() = ready && tts.isSpeaking

    fun stop() {
        if (ready) tts.stop()
    }

    fun shutdown() = tts.shutdown()
}

class Haptics(context: Context) {
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private fun effect(id: Int, fallbackMs: Long): VibrationEffect =
        if (Build.VERSION.SDK_INT >= 29) VibrationEffect.createPredefined(id)
        else VibrationEffect.createOneShot(fallbackMs, VibrationEffect.DEFAULT_AMPLITUDE)

    fun tick() = vibrator?.vibrate(effect(VibrationEffect.EFFECT_TICK, 12))
    fun press() = vibrator?.vibrate(effect(VibrationEffect.EFFECT_DOUBLE_CLICK, 40))
    fun heavy() = vibrator?.vibrate(effect(VibrationEffect.EFFECT_HEAVY_CLICK, 60))
}
