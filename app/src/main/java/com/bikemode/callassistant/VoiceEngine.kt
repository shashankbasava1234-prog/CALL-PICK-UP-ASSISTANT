package com.bikemode.callassistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.ToneGenerator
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

enum class Command { ANSWER, REJECT, END_CALL }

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

    private val recognizers = HashMap<Vocabulary, Recognizer>()

    /** Builds the recognisers ahead of time so listening starts instantly when needed. */
    fun prepare(vararg vocabularies: Vocabulary) {
        for (v in vocabularies) recognizer(v)
    }

    @Synchronized
    private fun recognizer(v: Vocabulary): Recognizer? {
        recognizers[v]?.let { return it }
        val m = loadModel() ?: return null
        return try {
            Recognizer(m, SAMPLE_RATE.toFloat(), v.grammar).also { recognizers[v] = it }
        } catch (e: Exception) {
            Log.e(TAG, "Could not create recogniser", e); null
        }
    }

    /** Short beep so the rider knows the app is listening now. */
    fun beep(viaHeadsetMic: Boolean) {
        try {
            val stream = if (viaHeadsetMic) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
            val tg = ToneGenerator(stream, 90)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
            Thread.sleep(180)
            tg.release()
        } catch (e: Exception) {
            Log.w(TAG, "Beep failed", e)
        }
    }

    /**
     * Listens for up to [timeoutMs] and returns the first command from [vocab] heard, or null.
     * With [usePartials] it reacts while you are still speaking instead of waiting for silence.
     * [onHeard] receives every recognised phrase (used by the in-app test).
     * [onListening] runs once the microphone is open (used to play the beep).
     */
    @SuppressLint("MissingPermission")
    fun listen(
        vocab: Vocabulary,
        timeoutMs: Long,
        usePartials: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onListening: () -> Unit = {},
        onHeard: (String) -> Unit = {},
    ): Command? {
        val rec = recognizer(vocab) ?: return null
        rec.reset()
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, SAMPLE_RATE),
            )
        } catch (e: Exception) {
            Log.e(TAG, "No microphone", e); return null
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) { recorder.release(); return null }

        return try {
            recorder.startRecording()
            onListening()
            val buf = ShortArray(1600) // 100 ms chunks keep reactions quick
            val end = System.currentTimeMillis() + timeoutMs
            var lastPartial = ""
            while (System.currentTimeMillis() < end && !isCancelled()) {
                val n = recorder.read(buf, 0, buf.size)
                if (n <= 0) continue
                if (rec.acceptWaveForm(buf, n)) {
                    val text = JSONObject(rec.result).optString("text")
                    if (text.isNotBlank()) onHeard(text)
                    vocab.classify(text)?.let { return it }
                    lastPartial = ""
                } else if (usePartials) {
                    val partial = JSONObject(rec.partialResult).optString("partial")
                    if (partial != lastPartial) {
                        lastPartial = partial
                        vocab.classify(partial)?.let { onHeard(partial); return it }
                    }
                }
            }
            val text = JSONObject(rec.finalResult).optString("text")
            if (text.isNotBlank()) onHeard(text)
            vocab.classify(text)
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
        synchronized(this) {
            recognizers.values.forEach { it.close() }
            recognizers.clear()
            model?.close()
            model = null
        }
    }

    companion object {
        private const val TAG = "VoiceEngine"
        private const val ASSET_MODEL_DIR = "model-en-us"
        private const val SAMPLE_RATE = 16000

        /** Said while the phone is ringing. Reject words are checked first. */
        val ANSWER_OR_REJECT = Vocabulary(
            linkedMapOf(
                "reject" to Command.REJECT, "decline" to Command.REJECT, "cut" to Command.REJECT,
                "receive" to Command.ANSWER, "answer" to Command.ANSWER, "accept" to Command.ANSWER,
                "pick up" to Command.ANSWER, "yes" to Command.ANSWER,
            )
        )

        /** Said during a call. Two-word phrases so normal conversation doesn't end the call. */
        val END_CALL = Vocabulary(
            linkedMapOf(
                "end call" to Command.END_CALL, "end the call" to Command.END_CALL,
                "hang up" to Command.END_CALL, "cut call" to Command.END_CALL, "cut the call" to Command.END_CALL,
            )
        )
    }
}

/** A small fixed set of phrases the recogniser is allowed to hear; everything else becomes [unk]. */
class Vocabulary(private val phrases: Map<String, Command>) {
    val grammar: String = (phrases.keys + "[unk]").joinToString(prefix = "[", postfix = "]") { "\"$it\"" }

    fun classify(text: String): Command? {
        val t = " ${text.lowercase()} "
        return phrases.entries.firstOrNull { t.contains(" ${it.key} ") }?.value
    }
}
