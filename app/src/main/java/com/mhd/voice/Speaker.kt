package com.mhd.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Vietnamese speech output using Microsoft Edge online TTS (no user API key).
 *
 * Primary: Edge TTS voices vi-VN-HoaiMyNeural / vi-VN-NamMinhNeural.
 * Fallback: Android local TextToSpeech if the device has a Vietnamese voice.
 *
 * Edge TTS uses an undocumented Microsoft service protocol and may change.
 * Internet access is required. Diagnostic log: adb logcat -s MhdVoiceTts.
 */
class Speaker(context: Context) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val requestSequence = AtomicLong(0L)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var destroyed = false
    @Volatile private var activeSocket: WebSocket? = null
    private var mediaPlayer: MediaPlayer? = null
    private var activeAudioFile: File? = null
    private var tts: TextToSpeech? = null
    private var localReady = false
    private var initializationFailed = false
    private var triedGoogleEngine = false
    private var pendingLocalText: String? = null

    init {
        startLocalEngine(null)
    }

    private fun startLocalEngine(enginePackage: String?) {
        if (destroyed) return
        try {
            val created = TextToSpeech(appContext, { status ->
                main.post { onLocalEngineInitialized(status, enginePackage) }
            }, enginePackage)
            tts = created
        } catch (e: Exception) {
            Log.w(TAG, "Cannot initialize local TTS", e)
            onLocalEngineUnavailable(enginePackage)
        }
    }

    private fun onLocalEngineInitialized(status: Int, requestedEngine: String?) {
        if (destroyed) return
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            onLocalEngineUnavailable(requestedEngine)
            return
        }
        val languageResult = try {
            engine.setLanguage(Locale.forLanguageTag("vi-VN"))
        } catch (_: Exception) {
            TextToSpeech.LANG_NOT_SUPPORTED
        }
        val supported = languageResult == TextToSpeech.LANG_AVAILABLE ||
            languageResult == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            languageResult == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
        Log.i(TAG, "Local TTS vi-VN supported=$supported result=$languageResult")
        if (!supported) {
            onLocalEngineUnavailable(requestedEngine ?: engine.defaultEngine)
            return
        }
        try {
            engine.setSpeechRate(0.95f)
            engine.setPitch(1.0f)
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { Log.d(TAG, "Local TTS completed") }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { Log.e(TAG, "Local TTS error") }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    Log.e(TAG, "Local TTS error code=$errorCode")
                }
            })
            localReady = true
            initializationFailed = false
            pendingLocalText?.also {
                pendingLocalText = null
                speakLocal(it)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to configure local TTS", e)
            onLocalEngineUnavailable(requestedEngine ?: engine.defaultEngine)
        }
    }

    private fun onLocalEngineUnavailable(enginePackage: String?) {
        localReady = false
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
        if (!triedGoogleEngine && enginePackage != GOOGLE_TTS && isPackageInstalled(GOOGLE_TTS)) {
            triedGoogleEngine = true
            startLocalEngine(GOOGLE_TTS)
            return
        }
        initializationFailed = true
        Log.i(TAG, "No local vi-VN voice; Edge TTS will provide Vietnamese speech")
    }

    private fun isPackageInstalled(packageName: String): Boolean = try {
        appContext.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: Exception) { false }

    /** New speech replaces any synthesis or playback already in progress. */
    fun speak(text: String) {
        if (text.isBlank()) return
        runOnMain {
            if (destroyed) return@runOnMain
            val id = requestSequence.incrementAndGet()
            cancelCurrent()
            Log.i(TAG, "Requesting Edge TTS voice=$DEFAULT_VOICE chars=${text.length}")
            startEdgeSynthesis(text.take(MAX_TEXT_CHARS), id)
        }
    }

    fun stop() {
        runOnMain {
            requestSequence.incrementAndGet()
            pendingLocalText = null
            cancelCurrent()
            try { tts?.stop() } catch (_: Exception) {}
        }
    }

    fun shutdown() {
        runOnMain {
            if (destroyed) return@runOnMain
            destroyed = true
            requestSequence.incrementAndGet()
            pendingLocalText = null
            cancelCurrent()
            try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
            tts = null
            http.dispatcher.cancelAll()
            http.connectionPool.evictAll()
        }
    }

    private fun startEdgeSynthesis(text: String, requestId: Long) {
        val connectionId = UUID.randomUUID().toString().replace("-", "")
        val requestIdHeader = UUID.randomUUID().toString().replace("-", "")
        val gec = generateSecMsGec()
        val url = "$EDGE_WS_URL?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&ConnectionId=$connectionId&Sec-MS-GEC=$gec&Sec-MS-GEC-Version=2-$EDGE_VERSION"
        val request = Request.Builder()
            .url(url)
            .header("Origin", ORIGIN)
            .header("User-Agent", USER_AGENT)
            .header("Cache-Control", "no-cache")
            .header("Pragma", "no-cache")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()

        val audio = ByteArrayOutputStream()
        val socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrent(requestId)) {
                    webSocket.close(1000, "Superseded")
                    return
                }
                activeSocket = webSocket
                try {
                    val timestamp = utcTimestamp()
                    val config = """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":false,"wordBoundaryEnabled":false},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                    webSocket.send(protocolFrame(
                        linkedMapOf(
                            "Content-Type" to "application/json; charset=utf-8",
                            "Path" to "speech.config"
                        ), config, timestamp
                    ))
                    val ssml = buildSsml(text, DEFAULT_VOICE)
                    webSocket.send(protocolFrame(
                        linkedMapOf(
                            "X-RequestId" to requestIdHeader,
                            "Content-Type" to "application/ssml+xml",
                            "X-Timestamp" to "${timestamp}Z",
                            "Path" to "ssml"
                        ), ssml, null
                    ))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to send Edge TTS request", e)
                    webSocket.cancel()
                    fallbackToLocal(text, requestId)
                }
            }

            override fun onMessage(webSocket: WebSocket, textMessage: String) {
                if (textMessage.contains("Path:turn.end", ignoreCase = true)) {
                    webSocket.close(1000, "Synthesis complete")
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!isCurrent(requestId)) return
                try {
                    val data = bytes.toByteArray()
                    if (data.size < 2) return
                    val headerLength = ((data[0].toInt() and 0xff) shl 8) or
                        (data[1].toInt() and 0xff)
                    val payloadStart = 2 + headerLength
                    if (payloadStart > data.size) return
                    val header = String(data, 2, headerLength, Charsets.UTF_8)
                    if (header.contains("Path:audio", ignoreCase = true) && payloadStart < data.size) {
                        synchronized(audio) { audio.write(data, payloadStart, data.size - payloadStart) }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Unable to parse Edge TTS audio frame", e)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (activeSocket === webSocket) activeSocket = null
                if (!isCurrent(requestId)) return
                val bytes = synchronized(audio) { audio.toByteArray() }
                if (bytes.isEmpty()) {
                    Log.e(TAG, "Edge TTS closed without audio: code=$code reason=$reason")
                    fallbackToLocal(text, requestId)
                } else {
                    Log.i(TAG, "Edge TTS received ${bytes.size} audio bytes")
                    saveAndPlay(bytes, requestId, text)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (activeSocket === webSocket) activeSocket = null
                if (!isCurrent(requestId)) return
                Log.e(TAG, "Edge TTS connection failed: HTTP=${response?.code}", t)
                fallbackToLocal(text, requestId)
            }
        })
        activeSocket = socket
    }

    private fun protocolFrame(headers: Map<String, String>, body: String, timestamp: String?): String {
        val values = LinkedHashMap<String, String>()
        if (timestamp != null) values["X-Timestamp"] = timestamp
        values.putAll(headers)
        return values.entries.joinToString("\r\n") { "${it.key}:${it.value}" } +
            "\r\n\r\n" + body
    }

    private fun buildSsml(text: String, voice: String): String {
        val escaped = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("'", "&apos;")
            .replace("\"", "&quot;")
        return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='vi-VN'>" +
            "<voice name='$voice'><prosody pitch='+0Hz' rate='+0%' volume='+0%'>" +
            escaped + "</prosody></voice></speak>"
    }

    private fun saveAndPlay(bytes: ByteArray, requestId: Long, originalText: String) {
        if (!isCurrent(requestId)) return
        try {
            val file = File.createTempFile("mhdvoice-edge-", ".mp3", appContext.cacheDir)
            file.writeBytes(bytes)
            main.post {
                if (!isCurrent(requestId) || destroyed) {
                    file.delete()
                    return@post
                }
                playFile(file, requestId, originalText)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not save Edge TTS audio", e)
            fallbackToLocal(originalText, requestId)
        }
    }

    private fun playFile(file: File, requestId: Long, originalText: String) {
        cancelPlayerOnly()
        try {
            val player = MediaPlayer()
            mediaPlayer = player
            activeAudioFile = file
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setOnPreparedListener {
                if (isCurrent(requestId) && !destroyed) {
                    Log.i(TAG, "Playing Microsoft Edge Vietnamese voice")
                    it.start()
                } else releasePlayer()
            }
            player.setOnCompletionListener { releasePlayer() }
            player.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "MP3 playback error what=$what extra=$extra")
                releasePlayer()
                fallbackToLocal(originalText, requestId)
                true
            }
            player.setDataSource(file.absolutePath)
            player.prepareAsync()
        } catch (e: Exception) {
            Log.e(TAG, "Unable to play Edge TTS MP3", e)
            releasePlayer()
            fallbackToLocal(originalText, requestId)
        }
    }

    private fun fallbackToLocal(text: String, requestId: Long) {
        main.post {
            if (!isCurrent(requestId) || destroyed) return@post
            if (text.isNotBlank() && localReady) {
                Log.w(TAG, "Edge TTS unavailable; using local vi-VN voice")
                speakLocal(text)
            } else {
                Log.e(TAG, "Edge TTS unavailable and this TV has no local Vietnamese TTS voice")
            }
        }
    }

    private fun speakLocal(text: String) {
        if (!localReady) {
            if (!initializationFailed) pendingLocalText = text
            return
        }
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        try {
            val result = tts?.speak(
                text, TextToSpeech.QUEUE_FLUSH, params,
                "mhdvoice-local-${requestSequence.get()}"
            )
            if (result != TextToSpeech.SUCCESS) Log.e(TAG, "Android TTS speak failed: $result")
        } catch (e: Exception) {
            Log.e(TAG, "Android local TTS error", e)
        }
    }

    private fun cancelCurrent() {
        try { activeSocket?.cancel() } catch (_: Exception) {}
        activeSocket = null
        cancelPlayerOnly()
    }

    private fun cancelPlayerOnly() {
        try {
            mediaPlayer?.setOnPreparedListener(null)
            mediaPlayer?.setOnCompletionListener(null)
            mediaPlayer?.setOnErrorListener(null)
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
        activeAudioFile?.delete()
        activeAudioFile = null
    }

    private fun releasePlayer() {
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        activeAudioFile?.delete()
        activeAudioFile = null
    }

    private fun isCurrent(id: Long): Boolean = !destroyed && requestSequence.get() == id

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun utcTimestamp(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date())
    }

    /**
     * Microsoft Edge TTS Sec-MS-GEC v2 token.
     *
     * The SHA-256 half hashes the Microsoft copyright prefix + timestamp/token.
     * The CS64 half uses the timestamp/token bytes and the first two little-endian
     * words of that SHA-256 digest as keys. This matches the v2 reference algorithm.
     */
    private fun generateSecMsGec(): String {
        val unixSeconds = System.currentTimeMillis() / 1000.0
        var ticks = unixSeconds + WINDOWS_EPOCH_SECONDS.toDouble()
        ticks -= ticks % 300.0
        ticks *= 10_000_000.0
        val tickText = String.format(Locale.US, "%.0f", ticks)
        val tokenInput = "$tickText$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)

        val digestInput = (TOKEN_PREFIX).toByteArray(Charsets.US_ASCII) + tokenInput
        val digest = MessageDigest.getInstance("SHA-256").digest(digestInput)
        val (cs64A, cs64B) = cs64Digest(tokenInput, digest)
        val checksum = ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cs64A)
            .putInt(cs64B)
            .array()
        return "${checksum.toHex()}-${digest.toHex()}".uppercase(Locale.US)
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Int, Int> {
        val keyA = readIntLe(digest, 0) or 1
        val keyB = readIntLe(digest, 4) or 1
        val factorA = keyA * 0x82893933.toInt()
        val factorB = keyB * 0x82893933.toInt()

        val coefficients = intArrayOf(
            0xE82E91B1.toInt(), 0x44DE24C6, 0x3BEB65BC, 0xC89C5933.toInt(),
            0x8D1EC211.toInt(), 0x314EF5D5, 0xE92491B1.toInt(), 0xF0A5B9D5.toInt(),
            0x06064CF3, 0xDA79FA60.toInt(), 0xBED20560.toInt(), 0x89F9C9F8.toInt(),
            0x35FA38C6, 0xCB49E3C6.toInt()
        )
        val offsetsBase = intArrayOf(
            0xB32700D0.toInt(), 0x88DFF51D.toInt(), 0x29514038, 0xB328CBDF.toInt(),
            0xD405B4D5.toInt(), 0x26E55F3C, 0x607801C6, 0x82B2C1FB.toInt(),
            0xFA51A3DA.toInt(), 0x207CC464, 0x3C3C74F3, 0xD2D14B61.toInt(),
            0xBB04A2C1.toInt(), 0xC5626167.toInt()
        )

        val terms = ArrayList<Int>()
        val offsets = ArrayList<Int>()
        for (i in coefficients.indices) {
            terms.add(coefficients[i] * (if (i % 2 == 0) factorA else factorB))
            offsets.add(offsetsBase[i])
        }

        val prefixed = ByteArray(data.size + 1)
        System.arraycopy(data, 0, prefixed, 1, data.size)
        val paddedLength = ((prefixed.size + 3) / 4) * 4
        val padded = prefixed.copyOf(paddedLength)
        var wordCount = paddedLength / 4
        if (wordCount % 2 != 0) wordCount++
        val words = IntArray(wordCount)
        for (i in 0 until paddedLength step 4) {
            words[i / 4] = readIntLe(padded, i)
        }

        for (i in words.indices) {
            val word = words[i]
            var term = word * (if (i % 2 == 0) keyA else keyB)
            var offset = rol16(word) * (if (i % 2 == 0) 0xEF0569FB.toInt() else 0xC31713DB.toInt())
            if (i == 0) {
                term += 0xF2F90B1A.toInt() * factorA
                offset += 0x0B1A0000
            }
            terms.add(term)
            offsets.add(offset)
        }

        var swapAcc = 0
        var swapLast = 0
        var state = 0
        var acc = 0
        for (i in terms.indices step 2) {
            val x = terms[i]
            val y = terms[i + 1]

            var t = rol16(offsets[i] + x)
            var q = t * 0x76F50F34
            swapAcc += rol16(q) * 0xC3EFEA97.toInt() + q

            t = rol16(offsets[i + 1] + y)
            q = t * 0x1881CE3C
            swapLast = rol16(q) * 0x35BD1EC9 + q
            swapAcc += swapLast

            state = state * keyA + x
            state = rol16(state) * 0xCF98B111.toInt()
            state = rol16(state) * 0x87085B9F.toInt()
            state = rol16(state) * 0x12CEB96D
            state = rol16(state) * 0x257E1D83
            acc += state

            t = state * keyB + y
            t = rol16(t) * 0xA27416F5.toInt()
            t = rol16(t) * 0xD38396FF.toInt()
            state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69.toInt()
            acc += state
        }
        return Pair(swapLast xor state, swapAcc xor acc)
    }

    private fun readIntLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)

    private fun rol16(value: Int): Int = (value shl 16) or (value ushr 16)

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }

    companion object {
        private const val TAG = "MhdVoiceTts"
        private const val GOOGLE_TTS = "com.google.android.tts"
        private const val DEFAULT_VOICE = "vi-VN-HoaiMyNeural"
        private const val MAX_TEXT_CHARS = 3000
        private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val TOKEN_PREFIX = "Copyright (C) Microsoft Corporation. All rights reserved."
        private const val WINDOWS_EPOCH_SECONDS = 11644473600L
        private const val EDGE_VERSION = "143.0.3650.75"
        private const val EDGE_WS_URL = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
        private const val ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0"
    }
}
