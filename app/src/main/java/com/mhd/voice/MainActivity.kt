package com.mhd.voice

import android.Manifest
import android.app.ActivityManager
import android.app.SearchManager
import android.app.Activity
import android.media.AudioManager
import android.media.ToneGenerator
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.util.Log
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : Activity(), RecognitionListener {
    private var speechRecognizer: SpeechRecognizer? = null
    private var voiceToneGenerator: ToneGenerator? = null
    private lateinit var statusText: TextView
    private lateinit var micCircle: FrameLayout
    private lateinit var waveView: WaveView
    private lateinit var waveMark: WaveMarkView
    private val handler = Handler(Looper.getMainLooper())
    private var routed = false
    private var waitingForReady = false
    private var usingKatnissService = false
    private var fallbackAttempted = false
    // Push-to-talk state for the physical remote microphone.
    private var waitForMicRelease = false
    private var micReleased = false
    private var finalTranscript: String? = null
    private var lastTranscript: String = ""
    // Recognizer lifecycle: keep the recognizer warm for a short while between
    // presses, and recreate it after any failure or stall.
    private var recognizerDirty = false
    private var usedReusedRecognizer = false
    private var reuseRetried = false
    private var stallCount = 0
    private var lastStartAt = 0L

    // Smart answers (weather / gold / fuel): card + optional spoken reply.
    private lateinit var infoPanel: InfoPanel
    private val infoExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var infoToken = 0
    private var speaker: Speaker? = null
    private val infoDismiss = Runnable { finish() }
    private val releaseCallback: () -> Unit = { handleMicrophoneReleased() }
    private val idleRelease = Runnable { if (!waitingForReady) releaseRecognizer() }

    private val readyTimeout = Runnable {
        if (waitingForReady && !routed) {
            waitingForReady = false
            recognizerDirty = true
            stallCount++
            Log.e(TAG, "SpeechRecognizer did not call onReadyForSpeech (stall #$stallCount)")
            if (stallCount == 1) {
                recoverStalledRecognizer()
            } else if (!tryDefaultRecognizerFallback(SpeechRecognizer.ERROR_CLIENT)) {
                showStatus("Dịch vụ giọng nói chưa phản hồi. Bấm OK để thử lại")
                waveView.animateWave(false)
            }
        }
    }

    private val retryAfterRestart = Runnable {
        if (!isFinishing && !routed) {
            try {
                beginRecognition(forceFresh = true)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to restart recognition after stall", e)
                showStatus("Dịch vụ giọng nói chưa phản hồi. Bấm OK để thử lại")
                waveView.animateWave(false)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        // Read app names in the background so the first command is not delayed.
        val appContext = applicationContext
        // Later, so it does not compete with opening the overlay.
        Thread { Thread.sleep(2000); launcherApps(appContext) }.start()
        // Key-up of the remote mic arrives in-process (no extra startActivity).
        VoiceAccessibilityService.onMicReleased = releaseCallback
        // Some Android 9 TV firmwares draw a translucent activity white unless the window
        // is explicitly non-opaque with a transparent background.
        window.setFormat(PixelFormat.TRANSLUCENT)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        )
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.attributes = window.attributes.apply {
            dimAmount = 0f
            gravity = Gravity.BOTTOM
        }
        buildOverlay()
        // Create the tone generator now so the ready beep is not delayed.
        try { voiceToneGenerator = voiceToneGenerator ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 65) }
        catch (_: Exception) {}
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showStatus("Không tìm thấy dịch vụ nhận diện giọng nói")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO)
        } else {
            startListening(waitForRelease = intent?.getBooleanExtra(VoiceAccessibilityService.EXTRA_REMOTE_MIC, false) == true)
        }
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
        if (intent?.action == VoiceAccessibilityService.ACTION_MIC_RELEASED) {
            handleMicrophoneReleased()
            return
        }
        // Two key handlers (this app's accessibility service and the launcher's) can both
        // react to one mic press. A second start inside this window is merged, not restarted.
        val recentlyStarted = !routed &&
            SystemClock.elapsedRealtime() - lastStartAt < DUPLICATE_START_WINDOW_MS
        if (intent?.getBooleanExtra(VoiceAccessibilityService.EXTRA_REMOTE_MIC, false) == true) {
            if (recentlyStarted) {
                waitForMicRelease = true
                micReleased = micKeyAlreadyReleased()
                Log.i(TAG, "Duplicate mic start merged into the running session")
            } else {
                routed = false
                startListening(waitForRelease = true)
            }
        } else if (intent?.action == Intent.ACTION_MAIN) {
            if (recentlyStarted) {
                Log.i(TAG, "Ignoring duplicate launcher start")
                return
            }
            // Launcher-style start while this singleTop host is still alive.
            routed = false
            startListening(waitForRelease = false)
        }
    }

    private fun buildOverlay() {
        // Translucent full-screen Activity: the same voice overlay can be launched
        // over the launcher or any foreground app by VoiceAccessibilityService.
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
            clipToPadding = false
        }

        waveView = WaveView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            animateWave(true)
            isClickable = false
            isFocusable = false
        }
        root.addView(waveView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        micCircle = FrameLayout(this).apply {
            isFocusable = true
            isClickable = true
            contentDescription = "MiHD Voice - bấm OK để nghe lại"
            setOnClickListener { startListening() }
            setBackgroundColor(Color.TRANSPARENT)
        }

        val screenWidth = resources.displayMetrics.widthPixels
        val rowWidth = (screenWidth - dp(72)).coerceAtLeast(dp(560))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
            clipChildren = false
            clipToPadding = false
        }

        // Left brand group: use a compact app icon plus explicit full text.
        // This avoids the first letter being clipped by transparent logo padding.
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.mhd_voice_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Logo MiHD Voice"
        }
        brand.addView(logo, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
            rightMargin = dp(10)
        })
        val brandText = TextView(this).apply {
            text = "MiHD Voice"
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            includeFontPadding = false
            maxLines = 1
            setShadowLayer(dp(5).toFloat(), 0f, 1f, 0xCC168BFF.toInt())
        }
        brand.addView(brandText, LinearLayout.LayoutParams(dp(176), dp(48)))
        row.addView(brand, LinearLayout.LayoutParams(dp(252), dp(54)))

        val divider = View(this).apply { setBackgroundColor(0x88FFFFFF.toInt()) }
        row.addView(divider, LinearLayout.LayoutParams(dp(1), dp(38)).apply {
            leftMargin = dp(10)
            rightMargin = dp(18)
        })

        waveMark = WaveMarkView(this).apply { setListening(true) }
        row.addView(waveMark, LinearLayout.LayoutParams(dp(300), dp(58)).apply {
            rightMargin = dp(22)
        })

        val statusGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF00DFFF.toInt())
                setStroke(dp(2), 0xFF168BFF.toInt())
            }
        }
        statusGroup.addView(statusDot, LinearLayout.LayoutParams(dp(14), dp(14)).apply {
            rightMargin = dp(14)
        })
        statusText = TextView(this).apply {
            text = "Đang lắng nghe..."
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(dp(5).toFloat(), 0f, 1f, 0xCC284BFF.toInt())
        }
        statusGroup.addView(statusText, LinearLayout.LayoutParams(0, dp(48), 1f))
        row.addView(statusGroup, LinearLayout.LayoutParams(0, dp(54), 1f))

        micCircle.addView(row, FrameLayout.LayoutParams(
            rowWidth,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        root.addView(micCircle, FrameLayout.LayoutParams(
            rowWidth,
            dp(76),
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = dp(18)
        })

        infoPanel = InfoPanel(this)
        root.addView(infoPanel, FrameLayout.LayoutParams(
            minOf(screenWidth - dp(72), dp(1040)).coerceAtLeast(dp(560)),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = dp(18) + dp(76) + dp(14)
        })

        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        )
        window.attributes = window.attributes.apply {
            dimAmount = 0f
            gravity = Gravity.TOP or Gravity.START
        }
        setContentView(root)
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }

    // Short, distinct notification tones: ready-to-listen and command-recognized.
    private fun playVoiceTone(toneType: Int) {
        try {
            if (voiceToneGenerator == null) {
                voiceToneGenerator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 65)
            }
            voiceToneGenerator?.startTone(toneType, 120)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to play voice notification tone", e)
        }
    }

    private fun micKeyAlreadyReleased(): Boolean =
        VoiceAccessibilityService.micUpSeq >= VoiceAccessibilityService.micDownSeq

    private fun startListening(waitForRelease: Boolean = false) {
        pauseVideo()
        cancelEndpoint()
        lastTranscript = ""
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO)
            return
        }
        try {
            hideInfo()
            handler.removeCallbacks(readyTimeout)
            handler.removeCallbacks(retryAfterRestart)
            lastStartAt = SystemClock.elapsedRealtime()
            stallCount = 0
            reuseRetried = false
            routed = false
            waitForMicRelease = waitForRelease
            // If the key was already released while the UI was starting, behave as tap-to-talk.
            micReleased = !waitForRelease || micKeyAlreadyReleased()
            finalTranscript = null
            lastTranscript = ""
            fallbackAttempted = false
            beginRecognition(forceFresh = false)
        } catch (e: Exception) {
            waitingForReady = false
            recognizerDirty = true
            handler.removeCallbacks(readyTimeout)
            Log.e(TAG, "Unable to start SpeechRecognizer", e)
            showStatus("Không khởi động được nhận dạng: ${e.javaClass.simpleName}")
            waveView.animateWave(false)
        }
    }

    /**
     * Starts one recognition run. The recognizer from the previous press is reused
     * (cancel + start) while it is healthy; it is recreated after errors, stalls or
     * when [forceFresh] is set.
     */
    private fun beginRecognition(forceFresh: Boolean) {
        waitingForReady = true
        handler.removeCallbacks(idleRelease)
        if (forceFresh || recognizerDirty || speechRecognizer == null) {
            releaseRecognizer()
            createKatnissOrDefaultRecognizer()
            recognizerDirty = false
            usedReusedRecognizer = false
        } else {
            usedReusedRecognizer = true
            try {
                speechRecognizer?.cancel()
            } catch (e: Exception) {
                Log.w(TAG, "Reused recognizer rejected cancel(); recreating", e)
                releaseRecognizer()
                createKatnissOrDefaultRecognizer()
                usedReusedRecognizer = false
            }
        }
        showListeningVisual()
        waveView.animateWave(true)
        speechRecognizer?.startListening(buildRecognitionIntent())
        handler.removeCallbacks(readyTimeout)
        handler.postDelayed(readyTimeout, if (stallCount == 0) FIRST_READY_TIMEOUT_MS else 7000L)
        // Free the recognizer binding if the user stops using the mic for a while.
        handler.postDelayed(idleRelease, RECOGNIZER_IDLE_MS)
        Log.i(TAG, "startListening requested; reused=$usedReusedRecognizer, stall=$stallCount, " +
            "recognizerAvailable=${SpeechRecognizer.isRecognitionAvailable(this)}")
    }

    private fun releaseRecognizer() {
        speechRecognizer?.let {
            try { it.cancel() } catch (_: Exception) {}
            try { it.destroy() } catch (_: Exception) {}
        }
        speechRecognizer = null
    }

    /** First stall: restart the Katniss process (same effect as "clear all") and retry fresh. */
    private fun recoverStalledRecognizer() {
        Log.w(TAG, "Recognizer stalled; restarting Katniss and retrying with a fresh recognizer")
        releaseRecognizer()
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.killBackgroundProcesses("com.google.android.katniss")
        } catch (e: Exception) {
            Log.w(TAG, "Unable to restart Katniss process", e)
        }
        showStatus("Đang kết nối lại nhận diện...")
        handler.removeCallbacks(retryAfterRestart)
        handler.postDelayed(retryAfterRestart, 500)
    }

    /**
     * MiHD Voice owns the UI and command routing. Katniss is used only as the
     * recognition backend; we never start Katniss UI or a second microphone
     * capture in parallel.
     */
    private fun createKatnissOrDefaultRecognizer() {
        val katnissPackage = "com.google.android.katniss"
        val xiaomiService = ComponentName(
            katnissPackage,
            "com.google.android.katniss.search.serviceapi.KatnissRecognitionService"
        )
        val googleTvService = ComponentName(
            katnissPackage,
            "com.google.android.apps.tvsearch.voice.recognition.KatnissRecognitionService"
        )
        fun exists(service: ComponentName) = try {
            packageManager.getServiceInfo(service, 0)
            true
        } catch (_: Exception) { false }
        // The Google TV name is used only on Android 12+ when the Xiaomi one is missing.
        // Android 11 and older always behave exactly as before.
        val katnissService = if (Build.VERSION.SDK_INT >= 31 &&
            !exists(xiaomiService) && exists(googleTvService)) googleTvService else xiaomiService
        Log.i(TAG, "Katniss recognition service: ${katnissService.className}")
        val katnissInstalled = try {
            packageManager.getPackageInfo(katnissPackage, 0)
            true
        } catch (_: Exception) { false }

        speechRecognizer = try {
            if (katnissInstalled) {
                usingKatnissService = true
                SpeechRecognizer.createSpeechRecognizer(this, katnissService)
            } else {
                usingKatnissService = false
                SpeechRecognizer.createSpeechRecognizer(this)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Katniss RecognitionService unavailable; using system default", e)
            usingKatnissService = false
            SpeechRecognizer.createSpeechRecognizer(this)
        }
        speechRecognizer?.setRecognitionListener(this)
    }

    private fun buildRecognitionIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
        putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
        putExtra(RecognizerIntent.EXTRA_PROMPT, "Hãy nói lệnh của bạn")
    }

    private fun tryDefaultRecognizerFallback(error: Int): Boolean {
        val recoverableServiceErrors = setOf(
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT
        )
        if (!usingKatnissService || fallbackAttempted || error !in recoverableServiceErrors) return false

        fallbackAttempted = true
        recognizerDirty = true
        Log.w(TAG, "Katniss recognition failed ($error); retrying once with system default service")
        handler.removeCallbacks(readyTimeout)
        waitingForReady = true
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).also {
                it.setRecognitionListener(this)
            }
            usingKatnissService = false
            showListeningVisual()
            waveView.animateWave(true)
            speechRecognizer?.startListening(buildRecognitionIntent())
            handler.postDelayed(readyTimeout, 7000)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "System default recognizer fallback failed", e)
            waitingForReady = false
            return false
        }
    }

    override fun onReadyForSpeech(params: Bundle?) {
        waitingForReady = false
        handler.removeCallbacks(readyTimeout)
        Log.i(TAG, "onReadyForSpeech")
        playVoiceTone(ToneGenerator.TONE_PROP_BEEP)
        showListeningVisual()
    }
    override fun onBeginningOfSpeech() {
        waitingForReady = false
        handler.removeCallbacks(readyTimeout)
        Log.i(TAG, "onBeginningOfSpeech")
        showListeningVisual()
    }
    override fun onRmsChanged(rmsdB: Float) { waveView.level = rmsdB }
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {
        Log.i(TAG, "onEndOfSpeech; waitingForMicRelease=$waitForMicRelease, micReleased=$micReleased")
        // Keep the recognized words visible; do not replace them with a processing label.
        waveView.animateWave(false)
        if (lastTranscript.isNotBlank()) showStatus(lastTranscript)
    }

    override fun onPartialResults(partialResults: Bundle?) {
        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
        if (!text.isNullOrBlank()) {
            Log.i(TAG, "onPartialResults: $text")
            lastTranscript = text
            showStatus(text)
            // Katniss waits about 4 s of silence before finishing. Once the words stop
            // changing, finish the command ourselves (only when no key release is expected).
            handler.removeCallbacks(endpoint)
            val bareVerb = normalize(text) in setOf("mo", "tim", "xem", "bat", "mo kenh", "tim kiem", "mo ung dung")
            if (!routed && (!waitForMicRelease || micReleased) && !bareVerb) {
                handler.postDelayed(endpoint, 700)
            }
        }
    }

    private var endpointStopped = false
    private var videoPaused = false
    private var openedSomething = false
    private var focusRequest: android.media.AudioFocusRequest? = null

    /** Pause whatever is playing so the microphone only hears the speaker. */
    private fun pauseVideo() {
        openedSomething = false
        val audio = getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        if (!videoPaused && audio.isMusicActive) {
            videoPaused = true
            mediaKey(audio, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
        }
        if (focusRequest == null && android.os.Build.VERSION.SDK_INT >= 26) {
            val request = android.media.AudioFocusRequest.Builder(
                android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).build()
            focusRequest = request
            audio.requestAudioFocus(request)
        }
    }

    private fun releaseAudio() {
        val request = focusRequest ?: return
        focusRequest = null
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            (getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager)
                .abandonAudioFocusRequest(request)
        }
    }

    private fun mediaKey(audio: android.media.AudioManager, code: Int) {
        audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
    }

    override fun startActivity(intent: Intent?) {
        openedSomething = true
        super.startActivity(intent)
    }

    /** Resume the video when the session ends without opening anything else. */
    override fun onStop() {
        releaseAudio()
        if (videoPaused && !openedSomething) {
            mediaKey(getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager,
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
        }
        videoPaused = false
        super.onStop()
    }

    private val endpoint = Runnable {
        if (!routed && finalTranscript == null) {
            Log.i(TAG, "Words stable, stopListening")
            endpointStopped = true
            speechRecognizer?.stopListening()
            handler.postDelayed(usePartial, 500)
        }
    }

    private val usePartial = Runnable {
        if (!routed && finalTranscript == null && lastTranscript.isNotBlank()) {
            Log.i(TAG, "Using partial result: $lastTranscript")
            speechRecognizer?.cancel()
            finalTranscript = lastTranscript
            waveView.animateWave(false)
            playVoiceTone(ToneGenerator.TONE_PROP_ACK)
            routeFinalTranscript()
        }
    }

    private fun cancelEndpoint() {
        endpointStopped = false
        handler.removeCallbacks(endpoint)
        handler.removeCallbacks(usePartial)
    }

    override fun onResults(results: Bundle?) {
        cancelEndpoint()
        if (routed) return
        Log.i(TAG, "onResults received")
        val hypotheses = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
        Log.i(TAG, "Hypotheses: $hypotheses")
        // The recognizer often mishears short app names ("tiktok lite" -> "tiktok online",
        // "kho ứng dụng" -> "khoá ứng dụng"). If any alternative is a known app shortcut,
        // use it; otherwise keep the top hypothesis exactly as before.
        val phrase = hypotheses.firstOrNull {
            appShortcutFor(normalize(it)) != null || matchVtvCabChannel(it) != null ||
                infoTypeFor(normalize(it)) != null
        } ?: hypotheses.firstOrNull()
        if (!phrase.isNullOrBlank() && !routed) {
            playVoiceTone(ToneGenerator.TONE_PROP_ACK)
            finalTranscript = phrase
            lastTranscript = phrase
            showStatus(phrase)
            if (!waitForMicRelease || micReleased) {
                routeFinalTranscript()
            } else {
                Log.i(TAG, "Final transcript ready; waiting for physical mic release")
            }
        } else if (!waitForMicRelease || micReleased) {
            showStatus("Chưa nhận được lệnh. Bấm OK để thử lại")
            waveView.animateWave(false)
        }
    }

    private fun handleMicrophoneReleased() {
        if (!waitForMicRelease || micReleased || routed) return
        micReleased = true
        Log.i(TAG, "Physical microphone released")
        if (finalTranscript != null) {
            routeFinalTranscript()
        } else {
            // Ask the recognizer to finalize any speech captured before key-up.
            try {
                speechRecognizer?.stopListening()
            } catch (e: Exception) {
                Log.w(TAG, "Unable to stop recognizer after mic release", e)
            }
        }
    }

    private fun routeFinalTranscript() {
        val phrase = finalTranscript?.takeIf { it.isNotBlank() } ?: return
        if (routed) return
        routed = true
        showStatus(phrase)
        handler.post { routeCommand(phrase) }
    }

    override fun onEvent(eventType: Int, params: Bundle?) {
        Log.d(TAG, "Recognition event: $eventType")
    }

    override fun onError(error: Int) {
        // An error right after our early stop must not lose the words already heard.
        if (endpointStopped && !routed && lastTranscript.isNotBlank()) {
            usePartial.run()
            cancelEndpoint()
            return
        }
        cancelEndpoint()
        if (routed) return
        waitingForReady = false
        handler.removeCallbacks(readyTimeout)
        if (routed) return
        if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            recognizerDirty = true
        }
        if (usedReusedRecognizer && !reuseRetried &&
            (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT)) {
            reuseRetried = true
            Log.w(TAG, "Reused recognizer failed ($error); retrying with a fresh one")
            try {
                beginRecognition(forceFresh = true)
                return
            } catch (e: Exception) {
                Log.e(TAG, "Fresh recognizer retry failed", e)
            }
        }
        if (tryDefaultRecognizerFallback(error)) return
        val message = when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "Lỗi thu âm (ERROR_AUDIO)"
            SpeechRecognizer.ERROR_CLIENT -> "Lỗi kết nối nhận dạng (ERROR_CLIENT)"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Chưa được cấp quyền micro"
            SpeechRecognizer.ERROR_NETWORK -> "Lỗi mạng khi nhận dạng"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Hết thời gian kết nối mạng"
            SpeechRecognizer.ERROR_NO_MATCH -> "Chưa nghe rõ. Bấm OK để thử lại"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Dịch vụ nhận dạng đang bận"
            SpeechRecognizer.ERROR_SERVER -> "Dịch vụ nhận dạng gặp lỗi máy chủ"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Không nghe thấy giọng nói. Bấm OK để thử lại"
            else -> "Lỗi nhận diện giọng nói ($error). Bấm OK để thử lại"
        }
        Log.e(TAG, "SpeechRecognizer onError: $error ($message)")
        showStatus(message)
        waveView.animateWave(false)
    }

    private fun routeCommand(raw: String) {
        val original = raw.trim()
        val normalized = normalize(original)

        // Search in YouTube only when the user explicitly names YouTube as
        // the destination (for example: "Mở HBO trong YouTube").
        val youtubeDestination = normalized.contains(" trong youtube") ||
            normalized.contains(" tren youtube") || normalized.startsWith("tim tren youtube ") ||
            normalized.startsWith("tim kiem tren youtube ")
        if (youtubeDestination) {
            val query = original
                .replace(Regex("(?i)\\b(mở|mo)\\b"), " ")
                .replace(Regex("(?i)\\b(trong|trên|tren)\\s+youtube\\b"), " ")
                .replace(Regex("(?i)\\byoutube\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            openYouTube(query)
            return
        }

        // Smart answers: "thời tiết hôm nay", "giá vàng hôm nay", "giá xăng dầu hôm nay".
        hideInfo()
        infoTypeFor(normalized)?.let {
            showInfo(it)
            return
        }

        // Directly opening YouTube is an app-launch command, not a search.
        if (normalized == "youtube" || normalized == "mo youtube" ||
            normalized == "mo ung dung youtube") {
            launchFirstAvailable(listOf("com.google.android.youtube.tv", "com.google.android.youtube"))
            return
        }

        // Numeric volume commands: "âm lượng lên 25", "đặt âm lượng 25",
        // "tăng tiếng âm lượng lên 25". The number is interpreted as 0-100%.
        val volumeNumber = Regex(
            "(?:am luong|tieng)\\s*(?:len|xuong|muc)?\\s*(\\d{1,3})|(?:len|xuong|muc)\\s*(\\d{1,3})\\s*(?:phan tram)?"
        ).find(normalized)?.let { match ->
            (match.groupValues[1].ifBlank { match.groupValues[2] }).toIntOrNull()
        }
        if (volumeNumber != null &&
            (normalized.contains("am luong") || normalized.contains("tieng") ||
                normalized.contains("phan tram"))) {
            setVolumePercent(volumeNumber)
            return
        }

        // Volume commands are handled locally by Android AudioManager.
        when {
            Regex("\\b(tang|to)\\s+(am luong|tieng)\\b|\\b(am luong|tieng)\\s+(to len|lon hon|tang)\\b")
                .containsMatchIn(normalized) -> { adjustVolume(AudioManager.ADJUST_RAISE); return }
            Regex("\\b(giam|nho)\\s+(am luong|tieng)\\b|\\b(am luong|tieng)\\s+(nho xuong|be hon|giam)\\b")
                .containsMatchIn(normalized) -> { adjustVolume(AudioManager.ADJUST_LOWER); return }
            normalized.contains("tat tieng") || normalized.contains("im lang") || normalized == "mute" -> {
                adjustVolume(AudioManager.ADJUST_MUTE); return
            }
            normalized.contains("bat tieng") || normalized == "unmute" -> {
                adjustVolume(AudioManager.ADJUST_UNMUTE); return
            }
        }

        // Explicit app shortcuts are resolved before channel matching.
        // MIX Image opens MiXplorer's image collection, not the generic launcher.
        if (normalized.contains("doi hinh nen") || normalized.contains("thay hinh nen")) {
            openMixImageSection()
            return
        }

        // App shortcuts: normalize polite lead-ins, then match only explicit
        // Store/TikTok commands. Keep these checks before channel/YouTube routing.
        val appCommand = normalized
            .replace(Regex("^(hay|vui long|lam on)\\s+"), "")
            .trim()

        if (appCommand == "kho ung dung" ||
            appCommand == "mo kho ung dung" ||
            appCommand == "mo cua hang ung dung" ||
            appCommand == "cua hang ung dung" ||
            appCommand == "mo cua hang" ||
            appCommand == "cua hang" ||
            appCommand == "store" ||
            appCommand == "mo store" ||
            appCommand == "jk store" ||
            appCommand == "mo jk store" ||
            appCommand == "mhd store" || appCommand == "mo mhd store" ||
            appShortcutFor(appCommand) == "store") {
            launchPackage("com.mhd.store")
            return
        }

        if (appCommand == "mo tiktok" ||
            appCommand == "tiktok" ||
            appCommand == "mo ung dung tiktok" ||
            appCommand == "ung dung tiktok" ||
            appCommand == "mo tiktok lite" ||
            appCommand == "tiktok lite" ||
            appCommand == "mo ung dung tiktok lite" ||
            appCommand == "ung dung tiktok lite" ||
            appShortcutFor(appCommand) == "tiktok") {
            launchPackage("com.zhiliaoapp.musically.go")
            return
        }
        if (normalized.contains("mhd sports") || normalized.contains("mihd sports") ||
            normalized.contains("jk sports") || normalized.contains("jksports") ||
            normalized.contains("ung dung the thao") || normalized.contains("app the thao") ||
            normalized == "the thao" ||
            normalized.startsWith("mo the thao")) {
            launchPackage("com.mhd.sports")
            return
        }

        // Route the explicit sound-settings command directly to Android's
        // dedicated sound settings screen before generic settings handling.
        if (normalized == "mo cai dat am thanh" ||
            normalized == "cai dat am thanh" ||
            normalized == "mo sound settings") {
            openSettings(Settings.ACTION_SOUND_SETTINGS)
            return
        }

        // Explicit app names and settings are resolved before generic channel
        // matching, so "Mở YouTube" and "Mở cài đặt Wi-Fi" stay unambiguous.
        when {
            normalized.contains("mihd tivi") || normalized.contains("mhd tivi") ||
                normalized.contains("mi hd tivi") || normalized.contains("jk tivi") || normalized.contains("jktivi") -> {
                launchPackage("com.mhd.tivi"); return
            }
            normalized.contains("bluetooth") -> { openSettings(Settings.ACTION_BLUETOOTH_SETTINGS); return }
            normalized.contains("wifi") || normalized.contains("wi fi") ||
                hasWord(normalized, "mang") -> {
                openSettings(Settings.ACTION_WIFI_SETTINGS); return
            }
            normalized.contains("am thanh") || hasWord(normalized, "loa") ||
                hasWord(normalized, "audio") || hasWord(normalized, "sound") -> {
                openSettings(Settings.ACTION_SOUND_SETTINGS); return
            }
            normalized.contains("man hinh") || normalized.contains("hien thi") ||
                normalized.contains("display") -> { openSettings(Settings.ACTION_DISPLAY_SETTINGS); return }
            normalized.contains("cai dat ung dung") || normalized.contains("quan ly ung dung") -> {
                openSettings(Settings.ACTION_APPLICATION_SETTINGS); return
            }
            normalized.contains("cai dat") || hasWord(normalized, "setting") ||
                hasWord(normalized, "settings") -> {
                openMainSettings(); return
            }
        }

        // Try a launcher app for explicit "open" commands first. If the
        // requested label is not an installed app, continue as a channel.
        // Order matters: an exact app label wins, then a playlist channel, and only
        // after that a fuzzy (startsWith/contains) app label. This keeps "Mở HBO" or
        // "Mở VTV1" from being hijacked by an unrelated app whose name merely contains it.
        val appPrefix = Regex("(?i)^(hay\\s+)?(mở|mo|khởi động|khoi dong|chạy|chay|bật|bat)\\s+(ứng dụng\\s+|ung dung\\s+)?")
        var requestedApp: String? = null
        if (appPrefix.containsMatchIn(original)) {
            val appName = original.replace(appPrefix, "").trim()
            if (appName.isNotBlank()) {
                requestedApp = appName
                if (openInstalledApp(appName, allowFuzzy = false)) return
            }
        }

        // MiHD TiVi is opened only when the spoken name matches an entry
        // in the supplied playlist. All other non-system commands become
        // YouTube searches instead of being misrouted to channel search.
        val channelName = matchPlaylistChannel(original)
        if (channelName != null) {
            openMhdTivi("Mở $channelName")
            return
        }

        if (requestedApp != null && openInstalledApp(requestedApp, allowFuzzy = true)) return

        // Keep direct app-opening commands separate; if the requested app
        // is not installed, search its spoken name on YouTube.
        val fallbackQuery = stripSearchFiller(original)
            .replace(Regex("(?i)^(mở|mo|xem|tìm|tim|tìm kiếm|tim kiem)\\s+"), "")
            .trim()
        openYouTube(fallbackQuery.ifBlank { original })
    }

    /**
     * Converts common spoken variants to a stable channel name. This is
     * deliberately ordered longest/specific first to prevent On Sports Plus
     * and On Sports New from collapsing into the shorter On Sports name.
     * All other playlist entries are passed through to MiHD TiVi unchanged.
     */
    // Names are synchronized from the supplied MiHD TiVi playlist.M3U.
    private val playlistChannelNames = listOf(
        "VTV1 HD",
        "VTV2 HD",
        "VTV3 HD",
        "VTV4 HD",
        "VTV5 HD",
        "VTV6 HD",
        "VTV7 HD",
        "VTV8 HD",
        "VTV9 HD",
        "VTV10 HD",
        "Vietnam Today",
        "ANTV HD",
        "QPVN HD",
        "HanoiTV1 HD",
        "HanoiTV2 HD",
        "TH Hải Phòng 1",
        "TH Hải Phòng 3",
        "TH Hưng Yên",
        "TH Bắc Ninh",
        "TH Quảng Ninh 1",
        "TH Quảng Ninh 3",
        "THVL1 | TH Vĩnh Long",
        "THVL2 | TH Vĩnh Long",
        "THVL3 | TH Vĩnh Long",
        "THVL4 | TH Vĩnh Long",
        "THVL5 | TH Vĩnh Long",
        "TH Phú Thọ",
        "TH Cao Bằng",
        "TH Điện Biên",
        "TH Lai Châu",
        "TH Lạng Sơn",
        "TH Lào Cai",
        "TH Tuyên Quang",
        "TH Sơn La",
        "TH Thái Nguyên",
        "TH Ninh Bình",
        "TH Thanh Hóa",
        "TH Thừa Thiên Huế",
        "TH Nghệ An",
        "TH Hà Tĩnh",
        "TH An Giang 1",
        "TH An Giang 2",
        "TH Cần Thơ 1",
        "TH Cần Thơ 2",
        "TH Cần Thơ 3",
        "ĐNRTV1 HD | TH Đồng Nai",
        "ĐNRTV2 HD | TH Đồng Nai",
        "TH Đồng Tháp 1",
        "TH Đồng Tháp 2",
        "TH Lâm Đồng 1",
        "TH Lâm Đồng 2",
        "TH Tây Ninh",
        "DaNangTV1",
        "DaNangTV2",
        "TH Gia Lai",
        "TH Khánh Hòa",
        "TH Khánh Hòa 1",
        "TH Đắk Lắk",
        "TH Quảng Ngãi",
        "TH Quảng Trị",
        "TH Cà Mau",
        "On Sports 50fps",
        "On Sports Plus 50fps",
        "On Sports News 50fps",
        "On Football 50fps",
        "On Golf",
        "ON Vie Giải Trí",
        "On Movies",
        "ON E- Channel",
        "On O2TV",
        "On BiBi",
        "ON Info TV",
        "ON Cine",
        "ON Style TV",
        "On Music",
        "ON TRENDING TV",
        "ON Vie Dramas",
        "ON V Family",
        "On Kids",
        "On Life",
        "On Info",
        "HTV1",
        "HTV2",
        "HTV3",
        "HTV4",
        "HTV5-BChannel",
        "HTV7",
        "HTV9",
        "HTV Thuần Việt",
        "HTV Plus HD",
        "HTV Du Lịch HD",
        "HTV Phim HD",
        "HTV Gia Đình HD",
        "HTV Phụ Nữ HD",
        "SCTV1 HD",
        "SCTV2 HD - TODAY TV",
        "SCTV3 - SEE TV",
        "SCTV4 HD",
        "SCTV5 HD",
        "SCTV6 HD",
        "SCTV7 HD",
        "SCTV8 HD",
        "SCTV9 HD",
        "SCTV10 HD",
        "SCTV11 HD",
        "SCTV12 HD",
        "SCTV13 HD",
        "SCTV14 HD",
        "SCTV15 HD",
        "SCTV16 HD",
        "SCTV17 HD",
        "SCTV18 HD",
        "SCTV19 HD",
        "SCTV20 HD",
        "SCTV21 HD",
        "SCTV22 HD",
        "SCTV Phim Tổng Hợp",
        "TVB Việt Nam",
        "Warner TV",
        "HBO",
        "AXN",
        "Cinemax",
        "CinemaWorld",
        "Box Movie 1",
        "Hollywood Classics",
        "Box Hits",
        "Dreamworks",
        "Music Box",
        "Woman",
        "Fashion TV",
        "Dmax",
        "Davinci",
        "Animal-planet",
        "Outdoor HD",
        "Channel News Asia",
        "Discovery",
        "Travel Living Channel",
        "Discovery Asia",
        "Asia Food Network HD",
        "NHK World Japan",
        "France 24",
        "DW - Deutsche Welle",
        "CNN",
        "Bloomberg",
        "BBC Lifestyle",
        "BBC World News",
        "BBC Earth",
        "Arirang",
        "KBS World",
        "MBC Yeosu",
        "GugakTV 국악방송 (1080p)",
        "Korea TV (1080p)",
        "OUN (1080p)",
        "BTN TV (1080p)",
        "ABN TV (720p)",
        "EBS+1",
        "EBS+2",
        "TV Chosun",
        "TVN",
        "EBS1",
        "EBS2",
        "EBS E",
        "EBS Kids Ⓢ",
        "CCTV-1 综合",
        "CCTV-2 财经",
        "CCTV-3 综艺",
        "CCTV-4 中文国际（亚）",
        "CCTV-4 中文国际（欧）",
        "CCTV-6 电影",
        "CCTV-7 国防军事",
        "CCTV-8 电视剧",
        "CCTV-9 纪录",
        "CCTV-10 科教",
        "CCTV-11 戏曲",
        "CCTV-12 社会与法",
        "CCTV-13 新闻",
        "CCTV-14 少儿",
        "CCTV-15 音乐",
        "CCTV-17 农业农村",
        "TV BRICS Chinese",
        "Sky Sport F1",
        "Sky Sport Tennis",
        "Canal+ Sport",
        "TNT Sports 1 4Mbps for 4G",
        "TNT Sports 2 4Mbps for 4G",
        "TNT Sports 3 4Mbps for 4G",
        "TNT Sports 4 4Mbps for 4G",
        "Canal+ Foot",
        "CANAL+ LIVE 1",
        "CANAL+ LIVE 2",
        "CANAL+ LIVE 3",
        "CANAL+ LIVE 4",
        "CANAL+ LIVE 5",
        "CANAL+ LIVE 6",
        "CANAL+ LIVE 7",
        "CANAL+ LIVE 8",
        "CANAL+ LIVE 9",
        "CANAL+ LIVE 10",
        "CANAL+ LIVE 11",
        "CANAL+ LIVE 12",
        "Polsat Sport 1",
        "Polsat Sport 2",
        "Polsat Sport 3",
        "Max Sport 1 HD",
        "Max Sport 2 HD",
        "Max Sport 4 HD",
        "Eurosport 1",
        "Eurosport 2",
        "NBC Sports NOW",
        "PGA TOUR",
        "GOLFPASS",
        "Triton Poker",
        "World Poker Tour",
        "Bowling TV",
        "ACC Digital Network",
        "Field & Stream TV",
        "beIN SPORTS XTRA",
        "Billiard TV",
        "SWAC TV",
        "Big 12 Studios",
        "PursuitUp",
        "Strongman Champions League",
        "Real Madrid TV",
        "ONE Championship",
        "UFC",
        "PFL MMA",
        "GLORY Kickboxing",
        "TNA Wrestling Channel",
        "HBO Boxing"
    )

    private fun matchPlaylistChannel(raw: String): String? {
        var spoken = normalize(raw)
        spoken = spoken
            .replace(Regex("^(hay )?(mo|xem|chuyen kenh|cho toi xem|bat)\\s+"), "")
            .replace(Regex("^kenh\\s+"), "")
            .replace(Regex("^truyen hinh\\s+"), "th ")
            .replace(Regex("\\s+(nhe|nha|di|len|giup toi)$"), "")
            .trim()
        if (spoken.isBlank()) return null

        // Speech recognition often drops the final "s" in Sports or omits
        // the plus sign. Resolve the three On Sports channels explicitly
        // before the general playlist comparison so none falls through to YouTube.
        when (spoken) {
            "on sport news", "on sports news", "on sport new", "on sports new",
            "on sport tin tuc", "on sports tin tuc" -> return "On Sports News 50fps"
            "on sport plus", "on sports plus", "on sport cong", "on sports cong",
            "on sport +", "on sports +" -> return "On Sports Plus 50fps"
            "on sport", "on sports" -> return "On Sports 50fps"
        }

        matchPlaylistExact(spoken)?.let { return it }

        // VTVCab (ON) channels: tolerant spoken forms ("on ti vi", "o hai", "vi e"...).
        matchVtvCabChannel(raw)?.let { return it }

        // Fallback: the recognizer may spell the channel number ("VTV ba").
        val withDigits = spokenLastNumberToDigit(spoken)
        if (withDigits != spoken) matchPlaylistExact(withDigits)?.let { return it }
        return null
    }

    // VTVCab "ON" channel group. Key = exact playlist name, value = spoken forms
    // after the leading "on" (already normalized: no diacritics, lower case).
    private val vtvCabAliases: List<Pair<String, List<String>>> = listOf(
        "On Sports 50fps" to listOf("sports", "sport"),
        "On Sports Plus 50fps" to listOf("sports plus", "sport plus", "sports cong", "sport cong"),
        "On Sports News 50fps" to listOf("sports news", "sport news", "sports new", "sport new", "sports tin tuc", "sport tin tuc"),
        "On Football 50fps" to listOf("football", "foot ball", "bong da"),
        "On Golf" to listOf("golf", "gon", "gon phu"),
        "ON Vie Giải Trí" to listOf("vie giai tri", "vi giai tri", "vie", "vi e giai tri", "vi e"),
        "On Movies" to listOf("movies", "movie", "mu vi", "mu vis", "phim"),
        "ON E- Channel" to listOf("e channel", "echannel", "i channel", "e chanel"),
        "On O2TV" to listOf("o2tv", "o2 tv", "o 2 tv", "o tv"),
        "On BiBi" to listOf("bibi", "bi bi", "bi bi tv"),
        "ON Info TV" to listOf("info tv", "in pho tv", "info tv hd"),
        "ON Cine" to listOf("cine", "cinema", "xi ne", "si ne", "sine", "xi nê"),
        "ON Style TV" to listOf("style tv", "style", "stai tv", "stail tv"),
        "On Music" to listOf("music", "mu zic", "miu zic", "mu sic", "nhac"),
        "ON TRENDING TV" to listOf("trending tv", "trending", "chen ding tv", "tren ding tv"),
        "ON Vie Dramas" to listOf("vie dramas", "vie drama", "vi drama", "vi dramas", "vie dram", "phim truyen hinh"),
        "ON V Family" to listOf("v family", "vi family", "ve family", "v fam", "vi fa mi ly"),
        "On Kids" to listOf("kids", "kid", "kit", "tre em"),
        "On Life" to listOf("life", "lai", "lai f", "lai phu"),
        "On Info" to listOf("info", "in pho", "in fo")
    )

    private fun editDistanceAtMostOne(a: String, b: String): Boolean {
        if (a == b) return true
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0
        while (i < a.length && i < b.length && a[i] == b[i]) i++
        return when {
            a.length == b.length -> a.substring(i + 1) == b.substring(i + 1)
            a.length < b.length -> a.substring(i) == b.substring(i + 1)
            else -> a.substring(i + 1) == b.substring(i)
        }
    }

    /**
     * Matches the VTVCab "ON" channel group from tolerant spoken forms. Accepts an
     * optional "VTVCab" prefix, the ASR spellings of "ON" (on/ong/an/om), "ti vi" for TV,
     * "o hai" for O2, and a one-character slip on names with 5+ letters.
     * Returns the exact playlist name, or null when the phrase is not an ON channel.
     */
    private fun matchVtvCabChannel(raw: String): String? {
        val cleaned = normalize(raw)
            .replace(Regex("^(hay )?(mo|xem|chuyen kenh|cho toi xem|bat)\\s+"), "")
            .replace(Regex("^kenh\\s+"), "")
            .replace(Regex("\\s+(nhe|nha|di|len|giup toi)$"), "")
            .trim()
        val m = Regex("^(?:vtv ?cab\\s+(?:(?:on|ong|an|om)\\s+)?|(?:on|ong|an|om)\\s+)(.+)$").find(cleaned)
            ?: return null
        val rest = m.groupValues[1]
            .replace(Regex("\\b(ti vi|tivi|ti ve|tv)\\b"), "tv")
            .replace(Regex("\\b(chanel|chanell|chennel|chanal)\\b"), "channel")
            .replace(Regex("\\bo hai\\b"), "o2")
            .trim()
        val compact = rest.replace(" ", "")
        if (compact.isEmpty()) return null

        // Exact (spacing-insensitive) match first.
        for ((name, aliases) in vtvCabAliases) {
            if (aliases.any { it.replace(" ", "") == compact }) return name
        }
        // Then a single-character slip, only when it points to exactly one channel.
        if (compact.length >= 5) {
            val hits = vtvCabAliases.filter { (_, aliases) ->
                aliases.any { a ->
                    val ac = a.replace(" ", "")
                    ac.length >= 5 && editDistanceAtMostOne(compact, ac)
                }
            }.map { it.first }.distinct()
            if (hits.size == 1) return hits[0]
        }
        return null
    }

    /**
     * Compares exact normalized playlist labels and common spoken forms
     * (HD/FHD/4K/frame-rate suffixes, text after a pipe, a missing "TH" prefix and
     * spacing differences such as "VTV 1" vs "VTV1").
     */
    private fun matchPlaylistExact(spoken: String): String? {
        val spokenCompact = spoken.replace(" ", "")
        for (name in playlistChannelNames) {
            val variants = linkedSetOf<String>()
            variants.add(normalize(name))
            name.split("|").forEach { part ->
                val v = normalize(part)
                if (v.isNotBlank()) variants.add(v)
            }
            variants.toList().forEach { v ->
                variants.add(v.replace(Regex("\\b(hd|fhd|uhd|4k|50fps|25fps)\\b"), " ").replace(Regex("\\s+"), " ").trim())
            }
            variants.toList().forEach { v ->
                if (v.startsWith("th ")) variants.add(v.removePrefix("th ").trim())
            }
            variants.removeAll { it.isBlank() }
            if (spoken in variants) return name
            if (spokenCompact.length >= 3 && variants.any { it.replace(" ", "") == spokenCompact }) return name
        }
        return null
    }

    private fun spokenLastNumberToDigit(spoken: String): String {
        val words = mapOf(
            "mot" to "1", "hai" to "2", "ba" to "3", "bon" to "4", "nam" to "5",
            "sau" to "6", "bay" to "7", "tam" to "8", "chin" to "9", "muoi" to "10"
        )
        val parts = spoken.split(" ")
        if (parts.size < 2) return spoken
        val digit = words[parts.last()] ?: return spoken
        return (parts.dropLast(1) + digit).joinToString(" ")
    }

    /** Whole-word match so short tokens such as "loa" or "mang" do not hit inside other words. */
    private fun hasWord(text: String, word: String): Boolean =
        Regex("\\b" + Regex.escape(word) + "\\b").containsMatchIn(text)

    private fun resolveChannelSpokenName(raw: String): String {
        val text = raw.trim()
        val normalizedText = normalize(text)
        // Check the longest/specific variants before the base channel. ASR may
        // return "On Sport Plus", "On Sports cộng", or a literal plus sign.
        val onSportsNew = Regex("\\bon\\s*sports?\\s+new\\b").containsMatchIn(normalizedText)
        val onSportsPlus = Regex("\\bon\\s*sports?\\s*(?:plus|cong)\\b").containsMatchIn(normalizedText) ||
            Regex("(?i)\\bon\\s*sports?\\s*\\+").containsMatchIn(text)
        val onSportsBase = Regex("\\bon\\s*sports?\\b").containsMatchIn(normalizedText)
        if (onSportsNew) return "On Sports New"
        if (onSportsPlus) return "On Sports Plus"
        if (onSportsBase) return "On Sports"

        val cleaned = text
            .replace(Regex("(?i)^(hay\\s+)?(mở|mo|xem|chuyển kênh|chuyen kenh|cho tôi xem|cho toi xem)\\s+"), "")
            .replace(Regex("(?i)^kênh\\s+|^kenh\\s+"), "")
            .replace(Regex("(?i)\\s+(nhé|nhe|đi|di|lên|len)$"), "")
            .trim()
        return cleaned
    }

    private fun setVolumePercent(percent: Int) {
        try {
            val audio = getSystemService(AUDIO_SERVICE) as AudioManager
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val safePercent = percent.coerceIn(0, 100)
            val target = (max * safePercent / 100f).toInt().coerceIn(0, max)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            showStatus("Âm lượng $safePercent%")
            handler.postDelayed({ if (!isFinishing) finish() }, 1500)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to set TV volume", e)
            showStatus("Không đặt được âm lượng")
            handler.postDelayed({ if (!isFinishing) finish() }, 1300)
        }
    }

    private fun adjustVolume(direction: Int) {
        try {
            val audio = getSystemService(AUDIO_SERVICE) as AudioManager
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            val message = when (direction) {
                AudioManager.ADJUST_RAISE -> "Đã tăng âm lượng"
                AudioManager.ADJUST_LOWER -> "Đã giảm âm lượng"
                AudioManager.ADJUST_MUTE -> "Đã tắt tiếng"
                else -> "Đã bật tiếng"
            }
            showStatus(message)
            handler.postDelayed({ if (!isFinishing) finish() }, 1100)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to adjust TV volume", e)
            showStatus("Không điều chỉnh được âm lượng")
            handler.postDelayed({ if (!isFinishing) finish() }, 1300)
        }
    }

    private fun launchFirstAvailable(packages: List<String>) {
        for (pkg in packages) {
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                try {
                    startActivity(intent)
                    finish()
                    return
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to launch $pkg", e)
                }
            }
        }
        showStatus("Không tìm thấy ứng dụng YouTube")
        handler.postDelayed({ finish() }, 1300)
    }

    private fun stripSearchFiller(value: String): String {
        return value.replace(
            Regex("(?i)^(hay\\s+|cho tôi\\s+|cho toi\\s+|tôi muốn\\s+|toi muon\\s+|hãy giúp tôi\\s+|hay giup toi\\s+|tìm giúp tôi\\s+|tim giup toi\\s+|mở giúp tôi\\s+|mo giup toi\\s+)+"), ""
        ).trim()
    }

    /** Opens an installed TV/mobile app by its visible launcher label. */
    private fun openInstalledApp(requestedName: String, allowFuzzy: Boolean = true): Boolean {
        val wanted = normalize(requestedName)
            .replace(Regex("^(ung dung )+"), "")
            .replace(Regex("\\s+(nhe|di|len)$"), "")
            .trim()
        if (wanted.isBlank()) {
            showStatus("Bạn hãy nói tên ứng dụng")
            waveView.animateWave(false)
            return false
        }

        val distinct = launcherApps(applicationContext)
        val match = distinct.firstOrNull { it.second == wanted }
            ?: if (allowFuzzy) {
                distinct.firstOrNull { it.second.startsWith(wanted) && wanted.length >= 3 }
                    ?: distinct.firstOrNull { wanted.length >= 3 && it.second.contains(wanted) }
            } else null

        if (match != null) {
            launchPackage(match.first)
            return true
        }
        return false
    }

    private fun openMhdTivi(query: String) {
        val channelName = query.replace(
            Regex("(?i)^(hay\\s+)?(mở|mo)\\s+(kênh\\s+|kenh\\s+)?"), ""
        ).trim().ifBlank { query.trim() }
        showStatus("Đang mở $channelName...")
        handler.postDelayed({
            try {
                val intent = Intent(Intent.ACTION_SEARCH).apply {
                    setClassName("com.mhd.tivi", "com.mhd.tivi.MainActivity")
                    // NEW_TASK is required: without it MiHD TiVi is pushed onto THIS host's
                    // task, on top of MainActivity, and the next remote-mic press only
                    // brings that task forward (MiHD TiVi stays on top, no overlay shown).
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    putExtra(SearchManager.QUERY, query)
                    putExtra("query", query)
                    putExtra(Intent.EXTRA_TEXT, query)
                    putExtra("android.intent.extra.ASSIST_QUERY", query)
                }
                try {
                    startActivity(intent)
                } catch (e: android.content.ActivityNotFoundException) {
                    // MiHD TiVi may use a different activity class name.
                    intent.component = null
                    intent.setPackage("com.mhd.tivi")
                    try {
                        startActivity(intent)
                    } catch (e2: android.content.ActivityNotFoundException) {
                        val launch = packageManager.getLeanbackLaunchIntentForPackage("com.mhd.tivi")
                            ?: packageManager.getLaunchIntentForPackage("com.mhd.tivi") ?: throw e2
                        launch.putExtras(intent)
                        startActivity(launch)
                    }
                }
                // Keep this singleTop voice host alive in its own task behind MiHD TiVi.
                // The next remote-mic press brings it forward and onNewIntent()
                // starts a fresh recognition session without requiring Back/Home.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    // Android 9 and older reuse a task snapshot of this translucent host as a
                    // white starting window when it returns to the front. Start fresh instead.
                    Log.i(TAG, "MiHD TiVi launched; closing MiHD Voice host (Android < 10)")
                    finish()
                } else {
                    Log.i(TAG, "MiHD TiVi launched; retaining MiHD Voice host for next mic session")
                }
            } catch (e: Exception) {
                showStatus("Không mở được MiHD TiVi")
                handler.postDelayed({ finish() }, 1600)
            }
        }, 0L)
    }

    private fun openMixImageSection() {
        try {
            val imageIntent = Intent("com.mixplorer.ACTION_OPEN_FOLDER").apply {
                setPackage("com.mixplorer")
                // MiXplorer exposes an image collection URI; include the virtual
                // folder path as a fallback for builds that consume path extras.
                data = Uri.parse("content://external/image")
                putExtra("path", "/Image")
                putExtra("com.mixplorer.extra.PATH", "/Image")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(imageIntent)
            // Android 10+: keep the host for the next mic press. Older versions start a fresh
            // translucent host each time (a reused one comes back with a white snapshot).
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) finish()
        } catch (e: Exception) {
            Log.w(TAG, "MiXplorer image action unavailable; opening MiXplorer", e)
            launchPackage("com.mixplorer")
        }
    }

    private fun openYouTube(query: String) {
        val clean = query.replace(Regex("(?i)^(mở|mo)\\s+youtube\\s*"), "").trim()
        val searchUrl = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(clean)}")
        // Cut the spoken reply and the microphone before handing over to the video app.
        releaseAudio()
        speaker?.stop()
        cancelEndpoint()
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        // Search in TizenTube when installed (found by name), otherwise in YouTube.
        val tizenTube = launcherApps(applicationContext)
            .firstOrNull { it.first.contains("tizentube") || it.second.contains("tizen") }?.first
        val packages = listOfNotNull(tizenTube, "com.google.android.youtube.tv", "com.google.android.youtube")
        Log.i(TAG, "Content search: $clean -> ${packages.first()}")
        for (pkg in packages) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, searchUrl).setPackage(pkg))
                finish()
                return
            } catch (_: ActivityNotFoundException) {}
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, searchUrl))
            finish()
        } catch (_: Exception) {
            showStatus("Không tìm thấy ứng dụng YouTube")
            handler.postDelayed({ finish() }, 1600)
        }
    }

    /**
     * "Mở cài đặt": opens the Xiaomi TV settings home, equivalent to
     * `adb shell am start -n com.xiaomi.mitv.settings/.entry.MainActivity`.
     * Falls back to Android's generic settings screen on TVs without that component.
     */
    private fun openMainSettings() {
        try {
            val intent = Intent().apply {
                component = ComponentName(
                    "com.xiaomi.mitv.settings",
                    "com.xiaomi.mitv.settings.entry.MainActivity"
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            finish()
            return
        } catch (e: Exception) {
            Log.w(TAG, "Xiaomi TV settings unavailable; using generic settings", e)
        }
        openSettings(Settings.ACTION_SETTINGS)
    }

    private fun openSettings(action: String) {
        try {
            startActivity(Intent(action))
            finish()
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_SETTINGS)); finish() }
            catch (_: Exception) { showStatus("Không mở được cài đặt"); handler.postDelayed({ finish() }, 1500) }
        }
    }

    private fun launchPackage(pkg: String) {
        val launch = packageManager.getLaunchIntentForPackage(pkg)
        if (launch != null) {
            try {
                startActivity(launch)
                finish()
            } catch (e: Exception) {
                Log.w(TAG, "Unable to launch $pkg", e)
                showStatus("Không mở được ứng dụng")
                handler.postDelayed({ finish() }, 1500)
            }
        } else {
            showStatus("Không tìm thấy ứng dụng")
            handler.postDelayed({ finish() }, 1500)
        }
    }

    // Tolerant matchers for the Store and TikTok Lite shortcuts. Input must already be
    // normalized (lowercase, no diacritics). TikTok variants the recognizer produces
    // for "TikTok Lite" (online, live, lai...) all open TikTok Lite as requested.
    private val tikTokShortcutRegex = Regex(
        """^(?:(?:hay|vui long|lam on)\s+)?(?:(?:mo|bat|chay|khoi dong)\s+)?(?:(?:ung dung|app)\s+)?""" +
            """(?:tik|tick|tich|tic|tit)\s?(?:tok|tock|toc|tac|tak)""" +
            """(?:\s?(?:lite|laite|lai|lat|go|online|on line|live))?$"""
    )
    private val storeShortcutRegex = Regex(
        """^(?:(?:hay|vui long|lam on)\s+)?(?:(?:mo|bat)\s+)?(?:kho|khoa)\s+ung dung$"""
    )

    private fun appShortcutFor(normalizedText: String): String? = when {
        tikTokShortcutRegex.matches(normalizedText) -> "tiktok"
        storeShortcutRegex.matches(normalizedText) -> "store"
        else -> null
    }

    private fun normalize(value: String): String = normalizeLabel(value)

    private fun showListeningVisual() {
        if (::statusText.isInitialized) {
            statusText.text = "Đang lắng nghe..."
            statusText.visibility = View.VISIBLE
        }
        if (::waveMark.isInitialized) waveMark.setListening(true)
        if (::waveView.isInitialized) waveView.visibility = View.VISIBLE
    }

    private fun showStatus(value: String) {
        if (::statusText.isInitialized) {
            statusText.text = value
            statusText.visibility = View.VISIBLE
        }
        if (::waveMark.isInitialized) waveMark.setListening(false)
        if (::waveView.isInitialized) waveView.visibility = View.VISIBLE
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------ smart answers

    private enum class InfoType { WEATHER, GOLD, FUEL }

    private fun infoTypeFor(normalized: String): InfoType? = when {
        normalized.contains("thoi tiet") || normalized.contains("du bao troi") ||
            normalized.contains("nhiet do hom nay") ||
            Regex("\\btroi (co )?mua\\b").containsMatchIn(normalized) -> InfoType.WEATHER
        normalized.contains("gia vang") || normalized.contains("vang sjc") || normalized.contains("gia sjc") ||
            normalized.contains("vang hom nay") -> InfoType.GOLD
        normalized.contains("gia xang") || normalized.contains("xang dau") ||
            normalized.contains("gia dau") || normalized.contains("gia nhien lieu") -> InfoType.FUEL
        else -> null
    }

    private fun hideInfo() {
        infoToken++
        handler.removeCallbacks(infoDismiss)
        speaker?.stop()
        if (::infoPanel.isInitialized) infoPanel.hide()
    }

    private fun showInfo(type: InfoType) {
        val token = ++infoToken
        handler.removeCallbacks(infoDismiss)
        val title = when (type) {
            InfoType.WEATHER -> "Thời tiết hôm nay"
            InfoType.GOLD -> "Giá vàng hôm nay"
            InfoType.FUEL -> "Giá xăng dầu hôm nay"
        }
        showStatus(title)
        waveView.animateWave(false)
        infoPanel.showLoading(title)
        scheduleInfoDismiss()
        infoExecutor.execute {
            try {
                when (type) {
                    InfoType.WEATHER -> {
                        val data = InfoProvider.loadWeather()
                        deliverInfo(token, data.speech) { infoPanel.showWeather(data) }
                    }
                    InfoType.GOLD -> {
                        val data = InfoProvider.loadGold(applicationContext)
                        deliverInfo(token, data.speech) { infoPanel.showBoard(data) }
                    }
                    InfoType.FUEL -> {
                        val data = InfoProvider.loadFuel()
                        deliverInfo(token, data.speech) { infoPanel.showBoard(data) }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Smart answer failed: $type", e)
                val message = if (e is java.net.UnknownHostException || e is java.net.SocketTimeoutException ||
                    e is java.net.ConnectException) {
                    "Không kết nối được Internet. Kiểm tra mạng rồi hỏi lại."
                } else {
                    e.message ?: "Không lấy được dữ liệu lúc này."
                }
                handler.post {
                    if (token == infoToken && !isFinishing) infoPanel.showError(title, message)
                }
            }
        }
    }

    private fun deliverInfo(token: Int, speech: String, render: () -> Unit) {
        handler.post {
            if (token != infoToken || isFinishing) return@post
            render()
            scheduleInfoDismiss()
            if (SPEAK_INFO_RESULTS) {
                if (speaker == null) speaker = Speaker(this)
                speaker?.speak(speech)
            }
        }
    }

    private fun scheduleInfoDismiss() {
        handler.removeCallbacks(infoDismiss)
        handler.postDelayed(infoDismiss, INFO_DISPLAY_MS)
    }

    // Android TV remotes send DPAD_CENTER/ENTER for the OK button.
    // The microphone icon is also clickable for touch-enabled devices.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.repeatCount == 0) startListening()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    finish()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_AUDIO && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startListening(waitForRelease = intent?.getBooleanExtra(VoiceAccessibilityService.EXTRA_REMOTE_MIC, false) == true)
        } else {
            showStatus("MiHD Voice cần quyền micro")
        }
    }

    override fun onDestroy() {
        waitingForReady = false
        if (VoiceAccessibilityService.onMicReleased === releaseCallback) {
            VoiceAccessibilityService.onMicReleased = null
        }
        handler.removeCallbacksAndMessages(null)
        infoToken++
        speaker?.shutdown()
        speaker = null
        infoExecutor.shutdownNow()
        speechRecognizer?.destroy()
        speechRecognizer = null
        try {
            voiceToneGenerator?.release()
        } catch (_: Exception) {}
        voiceToneGenerator = null
        super.onDestroy()
    }


    companion object {
        private const val REQUEST_AUDIO = 41
        private var appCache: List<Pair<String, String>> = emptyList()
        private var appCacheAt = 0L

        fun normalizeLabel(value: String): String {
            val decomposed = java.text.Normalizer.normalize(value.lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD)
            return decomposed.replace(Regex("\\p{Mn}+"), "")
                .replace('đ', 'd').replace(Regex("[^a-z0-9 ]"), " ")
                .replace(Regex("\\s+"), " ").trim()
        }

        /** Launcher apps with normalized labels; reading labels is slow on TV, so keep them. */
        @Synchronized
        fun launcherApps(context: android.content.Context): List<Pair<String, String>> {
            val now = SystemClock.elapsedRealtime()
            if (appCache.isNotEmpty() && now - appCacheAt < 120_000L) return appCache
            val pm = context.packageManager
            val found = mutableListOf<Pair<String, String>>()
            for (category in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
                try {
                    val query = Intent(Intent.ACTION_MAIN).addCategory(category)
                    pm.queryIntentActivities(query, PackageManager.MATCH_ALL).forEach { info ->
                        val label = normalizeLabel(info.loadLabel(pm).toString())
                        if (label.isNotBlank() && info.activityInfo.packageName != context.packageName) {
                            found.add(info.activityInfo.packageName to label)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to enumerate launcher apps", e)
                }
            }
            appCache = found.distinctBy { it.first }
            appCacheAt = now
            return appCache
        }

        private const val FIRST_READY_TIMEOUT_MS = 4500L
        private const val INFO_DISPLAY_MS = 60_000L
        private const val SPEAK_INFO_RESULTS = true
        private const val RECOGNIZER_IDLE_MS = 90_000L
        private const val DUPLICATE_START_WINDOW_MS = 1200L
        private const val TAG = "MhdVoice"
    }
}
