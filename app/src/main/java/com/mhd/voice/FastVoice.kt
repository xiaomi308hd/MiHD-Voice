package com.mhd.voice

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * Google TV (Android 12+) path: listen straight from the accessibility service with
 * Katniss in the background, then hand the text to MainActivity to run the command.
 */
class FastVoice(private val service: AccessibilityService) : RecognitionListener {
    private val handler = Handler(Looper.getMainLooper())
    private val windows = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val audio = service.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var recognizer: SpeechRecognizer? = null
    private var label: TextView? = null
    private var focus: AudioFocusRequest? = null
    private var busy = false
    private var startedAt = 0L
    private var lastPartial = ""
    private val usePartial = Runnable {
        if (busy && lastPartial.isNotBlank()) {
            Log.i(TAG, "Fast: final result slow, using partial: $lastPartial")
            recognizer?.cancel()
            deliver(arrayListOf(lastPartial))
        }
    }
    private val timeout = Runnable { fail("Không nhận được giọng nói") }
    private val hide = Runnable { removeLabel() }

    fun canRun() =
        service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            SpeechRecognizer.isRecognitionAvailable(service)

    fun start() {
        if (busy) return
        busy = true
        lastPartial = ""
        startedAt = SystemClock.elapsedRealtime()
        show("Đang lắng nghe...")
        try {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .build()
            focus = request
            audio.requestAudioFocus(request)
            val r = recognizer ?: create().also { it.setRecognitionListener(this); recognizer = it }
            r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, service.packageName)
            })
            handler.postDelayed(timeout, 9000)
        } catch (e: Exception) {
            Log.e(TAG, "Fast listen failed", e)
            fail("Không mở được nhận giọng nói")
        }
    }

    /** Key released. A short tap keeps listening until the speaker stops. */
    fun release() {
        if (busy && SystemClock.elapsedRealtime() - startedAt > 600) {
            Log.i(TAG, "Fast: release, stopListening")
            recognizer?.stopListening()
            handler.postDelayed(usePartial, 700)
        }
    }

    /** Bind the recognizer and read app names before the first key press. */
    fun warmUp() {
        if (canRun() && recognizer == null) {
            recognizer = create().also { it.setRecognitionListener(this) }
        }
        Thread { MainActivity.launcherApps(service.applicationContext) }.start()
    }

    private fun create(): SpeechRecognizer {
        val katniss = listOf(
            "com.google.android.apps.tvsearch.voice.recognition.KatnissRecognitionService",
            "com.google.android.katniss.search.serviceapi.KatnissRecognitionService"
        ).map { ComponentName("com.google.android.katniss", it) }.firstOrNull {
            try { service.packageManager.getServiceInfo(it, 0); true } catch (_: Exception) { false }
        }
        Log.i(TAG, "Fast recognizer: ${katniss?.className ?: "default"}")
        return if (katniss != null) SpeechRecognizer.createSpeechRecognizer(service, katniss)
        else SpeechRecognizer.createSpeechRecognizer(service)
    }

    private fun show(text: String) {
        handler.removeCallbacks(hide)
        label?.let { it.text = text; return }
        val view = TextView(service).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(48, 24, 48, 24)
            setBackgroundColor(0xCC101828.toInt())
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = 40 }
        try { windows.addView(view, params); label = view }
        catch (e: Exception) { Log.e(TAG, "Overlay failed", e) }
    }

    private fun removeLabel() {
        label?.let { try { windows.removeView(it) } catch (_: Exception) {} }
        label = null
    }

    private fun end() {
        busy = false
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(usePartial)
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
    }

    private fun fail(message: String) {
        end()
        recognizer?.destroy()
        recognizer = null
        show(message)
        handler.postDelayed(hide, 2000)
    }

    fun destroy() {
        end()
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
        removeLabel()
    }

    override fun onResults(results: Bundle?) {
        if (!busy) return
        val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        Log.i(TAG, "Fast results: $list")
        if (list.isNullOrEmpty()) return fail("Chưa nghe rõ")
        deliver(list)
    }

    private fun deliver(list: ArrayList<String>) {
        end()
        removeLabel()
        service.startActivity(Intent(service, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putStringArrayListExtra(EXTRA_HYPOTHESES, list))
    }

    override fun onPartialResults(partialResults: Bundle?) {
        if (!busy) return
        partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                Log.i(TAG, "Fast partial: $it")
                lastPartial = it
                show(it)
            }
    }

    override fun onError(error: Int) {
        Log.e(TAG, "Fast recognizer error $error")
        if (busy) fail("Lỗi nhận giọng nói ($error)")
    }

    override fun onReadyForSpeech(params: Bundle?) { Log.i(TAG, "Fast ready") }
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {
        Log.i(TAG, "Fast end of speech")
        handler.removeCallbacks(usePartial)
        handler.postDelayed(usePartial, 900)
    }
    override fun onEvent(eventType: Int, params: Bundle?) {}

    companion object {
        private const val TAG = "MhdVoice"
        const val EXTRA_HYPOTHESES = "com.mhd.voice.EXTRA_HYPOTHESES"
    }
}
