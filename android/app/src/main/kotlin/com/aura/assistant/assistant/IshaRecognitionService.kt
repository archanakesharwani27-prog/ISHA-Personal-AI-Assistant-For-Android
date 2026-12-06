package com.aura.assistant.assistant

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log
import com.aura.assistant.audio.IshaBluetoothAudioRouter

/**
 * Android RecognitionService entry backing IshaVoiceInteractionService.
 * Android requires a declared RecognitionService alongside VoiceInteractionService
 * before listing an app inside Settings -> Default apps -> Digital assistant app.
 */
class IshaRecognitionService : RecognitionService() {

    companion object {
        private const val TAG = "IshaRecognitionSvc"
    }

    private var delegateRecognizer: SpeechRecognizer? = null

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        Log.i(TAG, "onStartListening invoked")
        runCatching { IshaBluetoothAudioRouter.acquireVoiceRoute(applicationContext) }
        if (!SpeechRecognizer.isRecognitionAvailable(applicationContext)) {
            runCatching { listener?.error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY) }
            return
        }
        try {
            delegateRecognizer?.destroy()
            val rec = SpeechRecognizer.createSpeechRecognizer(applicationContext)
            delegateRecognizer = rec
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { runCatching { listener?.readyForSpeech(params) } }
                override fun onBeginningOfSpeech() { runCatching { listener?.beginningOfSpeech() } }
                override fun onRmsChanged(rmsdB: Float) { runCatching { listener?.rmsChanged(rmsdB) } }
                override fun onBufferReceived(buffer: ByteArray?) {
                    if (buffer != null) runCatching { listener?.bufferReceived(buffer) }
                }
                override fun onEndOfSpeech() { runCatching { listener?.endOfSpeech() } }
                override fun onError(error: Int) { runCatching { listener?.error(error) } }
                override fun onResults(results: Bundle?) {
                    runCatching { listener?.results(results) }
                    runCatching { IshaBluetoothAudioRouter.releaseVoiceRoute(applicationContext) }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    runCatching { listener?.partialResults(partialResults) }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val safeIntent = recognizerIntent ?: Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            rec.startListening(safeIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Delegate recognition start failed: ${e.message}")
            runCatching { listener?.error(SpeechRecognizer.ERROR_AUDIO) }
        }
    }

    override fun onCancel(listener: Callback?) {
        runCatching { delegateRecognizer?.cancel() }
        runCatching { IshaBluetoothAudioRouter.releaseVoiceRoute(applicationContext) }
    }

    override fun onStopListening(listener: Callback?) {
        runCatching { delegateRecognizer?.stopListening() }
    }

    override fun onDestroy() {
        runCatching { delegateRecognizer?.destroy() }
        delegateRecognizer = null
        super.onDestroy()
    }
}
