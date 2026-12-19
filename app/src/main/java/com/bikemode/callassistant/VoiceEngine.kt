package com.bikemode.callassistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class Command { ANSWER, REJECT }

/**
 * Speaks through the earphones (Android text-to-speech) and listens for "receive" / "reject"
 * fully offline (Vosk small English model, limited to a handful of words so wind and engine
 * noise are less likely to cause mistakes).
 *
 * All blocking methods must be called from a background thread.
 */
class VoiceEngine(context: Context) {
    private val ctx = context.applicationContext
    private val ttsReady = CountDownLatch(1)
    private val pending = ConcurrentHashMap<String, CountDownLatch>()
    @Volatile private var ttsOk = false
    private var model: Model? = null

    private val tts: TextToSpeech = TextToSpeech(ctx) { status ->
        ttsOk = status == TextToSpeech.SUCCESS
        if (ttsOk) configureTts()
        ttsReady.countDown()
    }

    private fun configureTts() {
        // Prefer an Indian English voice if the phone has one (better for Indian names), else US English.
        val preferred = listOf(Locale("en", "IN"), Locale.getDefault(), Locale.US)
        val locale = preferred.firstOrNull {
            tts.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE
        } ?: Locale.US
        tts.language = locale
        tts.setSpeechRate(0.95f)
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) { pending.remove(id)?.countDown() }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) { pending.remove(id)?.countDown() }
            override fun onError(id: String, errorCode: Int) { pending.remove(id)?.countDown() }
            override fun onStop(id: String, interrupted: Boolean) { pending.remove(id)?.countDown() }
        })
    }

    /** Speaks [text] and waits until it has finished (or [isCancelled] becomes true). */
    fun speak(text: String, isCancelled: () -> Boolean = { false }) {
        ttsReady.await(5, TimeUnit.SECONDS)
        if (!ttsOk) return
        val id = UUID.randomUUID().toString()
        val done = CountDownLatch(1)
        pending[id] = done
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        val deadline = System.currentTimeMillis() + 20_000
        while (!done.await(100, TimeUnit.MILLISECONDS)) {
            if (isCancelled()) { tts.stop(); break }
            if (System.currentTimeMillis() > deadline) break
        }
        pending.remove(id)
    }

    /** Loads (and on first run unpacks) the offline speech model. Safe to call repeatedly. */
    @Synchronized
    fun loadModel(): Model? {
        model?.let { return it }
        return try {
            val dir = File(ctx.filesDir, "vosk-model")
            val stamp = ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
            val marker = File(dir, ".installed-$stamp")
            if (!marker.exists()) {
                dir.deleteRecursively()
                copyAssets(ASSET_MODEL_DIR, dir)
                marker.createNewFile()
            }
            Model(dir.absolutePath).also { model = it }
        } catch (e: Throwable) {
            Log.e(TAG, "Could not load speech model", e)
            null
        }
    }

    private fun copyAssets(path: String, target: File) {
        val children = ctx.assets.list(path) ?: emptyArray()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            ctx.assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } }
        } else {
            target.mkdirs()
            for (child in children) copyAssets("$path/$child", File(target, child))
        }
    }

    /**
     * Listens for up to [timeoutMs] and returns the first command heard, or null.
     * [onHeard] receives every recognised phrase (used by the in-app test).
     */
    @SuppressLint("MissingPermission")
    fun listen(
        timeoutMs: Long,
        isCancelled: () -> Boolean = { false },
        onHeard: (String) -> Unit = {},
    ): Command? {
        val m = loadModel() ?: return null
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, rate),
            )
        } catch (e: Exception) {
            Log.e(TAG, "No microphone", e); return null
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) { recorder.release(); return null }

        return try {
            Recognizer(m, rate.toFloat(), GRAMMAR).use { rec ->
                recorder.startRecording()
                val buf = ShortArray(2048)
                val end = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < end && !isCancelled()) {
                    val n = recorder.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    if (rec.acceptWaveForm(buf, n)) {
                        val text = JSONObject(rec.result).optString("text")
                        if (text.isNotBlank()) onHeard(text)
                        classify(text)?.let { return@use it }
                    }
                }
                val text = JSONObject(rec.finalResult).optString("text")
                if (text.isNotBlank()) onHeard(text)
                classify(text)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Listening failed", e)
            null
        } finally {
            try { recorder.stop() } catch (_: Exception) {}
            recorder.release()
        }
    }

    fun shutdown() {
        tts.stop()
        tts.shutdown()
        synchronized(this) { model?.close(); model = null }
    }

    companion object {
        private const val TAG = "VoiceEngine"
        private const val ASSET_MODEL_DIR = "model-en-us"

        private val ANSWER_WORDS = listOf("receive", "answer", "accept", "pick up")
        private val REJECT_WORDS = listOf("reject", "decline", "cut")

        // Only these words can be recognised; everything else becomes [unk].
        private val GRAMMAR = (ANSWER_WORDS + REJECT_WORDS + "[unk]")
            .joinToString(prefix = "[", postfix = "]") { "\"$it\"" }

        fun classify(text: String): Command? {
            val t = " ${text.lowercase()} "
            if (REJECT_WORDS.any { t.contains(" $it ") }) return Command.REJECT
            if (ANSWER_WORDS.any { t.contains(" $it ") }) return Command.ANSWER
            return null
        }
    }
}
