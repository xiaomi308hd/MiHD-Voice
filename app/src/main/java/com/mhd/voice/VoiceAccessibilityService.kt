package com.mhd.voice

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent

/**
 * Receives the TV remote microphone key through Android's accessibility
 * key-filter path. The Xiaomi remote reports this key as scanCode 63 and
 * keyCode UNKNOWN (0) on the target MiTV firmware.
 */
class VoiceAccessibilityService : AccessibilityService() {
    private var micKeyDown = false
    private var fast: FastVoice? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (Build.VERSION.SDK_INT >= 31) {
            fast = FastVoice(this)
            instance = this
            // Read app names once in the background so the first command is not delayed.
            Thread { MainActivity.launcherApps(applicationContext) }.start()
        }
        Log.i(TAG, "MiHD Voice key filter connected")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val isMicrophoneKey = event.scanCode == MIC_SCAN_CODE ||
            event.keyCode == KeyEvent.KEYCODE_VOICE_ASSIST ||
            event.keyCode == KeyEvent.KEYCODE_ASSIST

        if (!isMicrophoneKey) return false

        val quick = fast
        if (quick != null && quick.canRun()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) quick.start()
            if (event.action == KeyEvent.ACTION_UP) quick.release()
            return true
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                micKeyDown = true
                if (event.repeatCount == 0) {
                    micDownSeq++
                    launchVoiceUi()
                }
                // Consume down/repeat so firmware does not also open Katniss SearchActivity.
                return true
            }
            KeyEvent.ACTION_UP -> {
                val wasMicKeyDown = micKeyDown
                micKeyDown = false
                if (wasMicKeyDown) {
                    micUpSeq = micDownSeq
                    notifyMicrophoneReleased()
                }
                return wasMicKeyDown
            }
        }
        return true
    }

    /**
     * The key-up is delivered in-process to the running voice host. It no longer calls
     * startActivity(): that re-raised the task on every release and could even create a
     * brand-new overlay (and microphone session) after a command had already finished.
     */
    private fun notifyMicrophoneReleased() {
        val callback = onMicReleased ?: return
        mainHandler.post {
            try {
                callback()
                Log.i(TAG, "Microphone release forwarded to MiHD Voice")
            } catch (e: Exception) {
                Log.e(TAG, "Unable to forward microphone release", e)
            }
        }
    }

    private fun launchVoiceUi() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLaunchAt < LAUNCH_DEBOUNCE_MS) {
            Log.d(TAG, "Ignoring duplicate microphone key")
            return
        }
        lastLaunchAt = now

        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_REMOTE_MIC, true)
            }
            // No window animation: the overlay appears as soon as the activity is ready.
            // The no-animation start is only used on Android 10+; older firmwares can
            // draw the translucent overlay white when a custom animation is requested.
            val options = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle()
            } else {
                null
            }
            startActivity(intent, options)
            Log.i(TAG, "Microphone key intercepted; launching MiHD Voice")
        } catch (e: Exception) {
            Log.e(TAG, "Unable to launch MiHD Voice from accessibility service", e)
        }
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        Log.w(TAG, "MiHD Voice key filter unbound")
        return super.onUnbind(intent)
    }

    /** Used when the key arrives through the system assistant instead of this filter. */
    fun startFast(): Boolean {
        val quick = fast?.takeIf { it.canRun() } ?: return false
        quick.start()
        return true
    }

    override fun onDestroy() {
        fast?.destroy()
        fast = null
        instance = null
        Log.w(TAG, "MiHD Voice key filter destroyed")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MhdVoiceKey"
        private const val MIC_SCAN_CODE = 63
        private const val LAUNCH_DEBOUNCE_MS = 350L
        const val EXTRA_REMOTE_MIC = "com.mhd.voice.EXTRA_REMOTE_MIC"
        const val ACTION_MIC_RELEASED = "com.mhd.voice.ACTION_MIC_RELEASED"
        @Volatile private var lastLaunchAt = 0L
        @Volatile var instance: VoiceAccessibilityService? = null

        // Press/release counters let the voice host tell whether the key was already
        // released by the time its UI finished starting.
        @Volatile var micDownSeq = 0L
        @Volatile var micUpSeq = 0L
        @Volatile var onMicReleased: (() -> Unit)? = null
    }
}
