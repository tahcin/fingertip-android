// Voice input with Android SpeechRecognizer. Uses the on-device recognizer when the phone has one
// (Android 12+ with an offline language pack), otherwise the system recognizer with EXTRA_PREFER_OFFLINE.
package tech.tahcin.fingertip.core

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

class Listener(private val context: Context) {
    class Result(val text: String?, val onDevice: Boolean, val error: Int? = null)

    private var recognizer: SpeechRecognizer? = null
    private var onDevice = false
    private var deviceFailed = false
    var listening = false
        private set

    val supported get() = SpeechRecognizer.isRecognitionAvailable(context) ||
        (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context))

    private fun create(): SpeechRecognizer {
        recognizer?.destroy()
        val useDevice = !deviceFailed && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        onDevice = useDevice
        return (if (useDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context) else SpeechRecognizer.createSpeechRecognizer(context))
            .also { recognizer = it }
    }

    /** Must be called on the main thread. [done] runs on the main thread with the best transcript or null. */
    fun listen(done: (Result) -> Unit) {
        if (listening) return
        val r = create()
        listening = true
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                listening = false
                done(Result(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull(), onDevice))
            }

            override fun onError(error: Int) {
                listening = false
                Log.w("Fingertip", "speech error $error (onDevice=$onDevice)")
                // The on-device recognizer fails when its language pack is missing: retry once with the system one.
                if (onDevice && error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    deviceFailed = true
                    listen(done)
                    return
                }
                done(Result(null, onDevice, error))
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
        }
        r.startListening(intent)
    }

    fun stop() {
        recognizer?.stopListening()
    }

    fun destroy() {
        recognizer?.destroy()
        recognizer = null
    }
}
