package com.melodiq.granpaphone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Озвучка (встроенный синтез речи Android) плюс звуковые и вибро-сигналы. */
class Speaker(private val ctx: Context) {

    private val main = Handler(Looper.getMainLooper())
    private val prefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
    private var gen = 0
    private var tts: TextToSpeech = create()
    private val pending = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private var restarts = 0

    /** Новый экземпляр синтеза. Старый (если «отвалился») выбрасываем. */
    private fun create(): TextToSpeech {
        val g = ++gen
        return TextToSpeech(ctx) { status -> main.post { if (g == gen) onInit(status) } }
    }

    /**
     * Синтез речи на некоторых телефонах со временем «отваливается» (система выгружает движок):
     * фразы молча пропадают. Тогда пересоздаём его и повторяем фразу.
     */
    private fun restart(retry: Triple<String, Boolean, (() -> Unit)?>? = null) {
        ready = false
        failed = false
        callbacks.clear()
        pending.clear()
        if (retry != null) synchronized(queued) { queued.add(retry) }
        try { tts.shutdown() } catch (_: Exception) {}
        tts = create()
    }
    private val callbacks = ConcurrentHashMap<String, () -> Unit>()
    private val queued = mutableListOf<Triple<String, Boolean, (() -> Unit)?>>()
    private var counter = 0

    @Volatile var ready = false
        private set
    @Volatile var failed = false
        private set
    @Volatile var languageOk = false
        private set

    private val tone: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_ALARM, 90)
    } catch (e: Exception) {
        null
    }

    private fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            failed = true
            flushQueued()
            // Попробовать ещё раз позже: движок мог быть занят обновлением.
            if (restarts++ < 20) main.postDelayed({ if (failed) restart() }, 10_000)
            return
        }
        restarts = 0
        val r = tts.setLanguage(Phrases.of(ctx).ttsLocale)
        languageOk = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        // Спокойная манера: чуть медленнее и чуть ниже обычного.
        tts.setSpeechRate(0.85f)
        tts.setPitch(0.9f)
        applyVoice()
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                utteranceId?.let { pending.remove(it) }
                talking = true
            }

            override fun onDone(utteranceId: String?) {
                utteranceId?.let { pending.remove(it) }
                talking = false
                lastSpokeAt = System.currentTimeMillis()
                val cb = utteranceId?.let { callbacks.remove(it) } ?: return
                main.post { cb() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                onDone(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                onDone(utteranceId)
            }
        })
        ready = true
        flushQueued()
    }

    private fun flushQueued() {
        val copy = synchronized(queued) { queued.toList().also { queued.clear() } }
        copy.forEach { say(it.first, it.second, it.third) }
    }

    /**
     * Сказать фразу. flush=true прерывает то, что говорилось до этого.
     * onDone вызывается в главном потоке, когда фраза договорена.
     */
    fun say(text: String, flush: Boolean = true, onDone: (() -> Unit)? = null) {
        if (failed) {
            // Синтез речи не работает: хотя бы не застрять в диалоге.
            if (onDone != null) main.postDelayed({ onDone() }, 300)
            return
        }
        if (!ready) {
            synchronized(queued) { queued.add(Triple(text, flush, onDone)) }
            return
        }
        if (flush) { callbacks.clear(); pending.clear() }
        ensureVoice()
        val id = "u${counter++}"
        if (onDone != null) callbacks[id] = onDone
        pending.add(id)
        val r = try {
            tts.speak(text, if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, Bundle(), id)
        } catch (e: Exception) { TextToSpeech.ERROR }
        if (r == TextToSpeech.ERROR) {
            callbacks.remove(id)
            pending.remove(id)
            restart(Triple(text, flush, onDone))
            return
        }
        // Сторож: фраза так и не началась — движок умер молча. Пересоздаём и повторяем.
        val g = gen
        main.postDelayed({
            if (g == gen && pending.contains(id) && !talking && !tts.isSpeaking) {
                val cb = callbacks.remove(id)
                restart(Triple(text, flush, cb))
            }
        }, 6000L)
    }

    /** Голос мог сброситься на системный (после перезапуска движка) — вернуть выбранный. */
    private fun ensureVoice() {
        try {
            val want = wantedVoice() ?: return
            if (tts.voice?.name != want.name) tts.voice = want
        } catch (_: Exception) {}
    }

    fun stop() {
        callbacks.clear()
        pending.clear()
        synchronized(queued) { queued.clear() }
        if (ready) tts.stop()
    }

    val isSpeaking: Boolean get() = ready && tts.isSpeaking

    @Volatile private var talking = false
    @Volatile var lastSpokeAt = 0L
        private set

    /** Помощник сам говорит или только что договорил — микрофон слышит его же голос. */
    val selfAudible: Boolean
        get() = talking || isSpeaking || System.currentTimeMillis() - lastSpokeAt < 1200

    // ---------- выбор голоса ----------

    /** Русские голоса, которые работают без интернета и уже скачаны. */
    /** Сменить язык речи (после смены языка интерфейса). */
    fun setLanguage(locale: Locale) {
        if (!ready) return
        try {
            val r = tts.setLanguage(locale)
            languageOk = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
            applyVoice()
        } catch (_: Exception) {}
    }

    private fun lang() = Phrases.of(ctx).ttsLocale.language

    /** Голоса текущего языка, которые работают без интернета и уже скачаны. */
    fun russianVoices(): List<Voice> = languageVoices()

    fun languageVoices(): List<Voice> {
        if (!ready) return emptyList()
        return try {
            tts.voices.orEmpty()
                .filter { v ->
                    v.locale.language == lang() &&
                        !v.isNetworkConnectionRequired &&
                        !v.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
                }
                .sortedBy { it.name }
        } catch (e: Exception) {
            emptyList()
        }
    }

    val currentVoiceName: String?
        get() = if (ready) try { tts.voice?.name } catch (e: Exception) { null } else null

    fun selectVoice(name: String) {
        val v = russianVoices().firstOrNull { it.name == name } ?: return
        cachedVoice = v
        try { tts.voice = v } catch (_: Exception) {}
        prefs.edit().putString("name_" + lang(), name).apply()
    }

    private var cachedVoice: Voice? = null

    private fun wantedVoice(): Voice? {
        val saved = prefs.getString("name_" + lang(), null) ?: prefs.getString("name", null)
        cachedVoice?.let { if (saved == null || it.name == saved) return it }
        val list = russianVoices()
        if (list.isEmpty()) return null
        // По умолчанию — мужской голос: «Голос 6» из списка, иначе угадываем мужской.
        val v = list.firstOrNull { it.name == saved } ?: list.getOrNull(5) ?: guessMale(list) ?: list.first()
        cachedVoice = v
        return v
    }

    private fun applyVoice() {
        cachedVoice = null
        val v = wantedVoice() ?: return
        try { tts.voice = v } catch (_: Exception) {}
    }

    /** Имена голосов не говорят о поле явно; угадываем по известным мужским голосам Google. */
    private fun guessMale(list: List<Voice>): Voice? {
        fun n(v: Voice) = v.name.lowercase(Locale.ROOT)
        return list.firstOrNull { n(it).contains("male") && !n(it).contains("female") }
            ?: list.firstOrNull { n(it).contains("rud") }
            ?: list.firstOrNull { n(it).contains("ruf") }
    }

    /** Сигнал «говорите»: короткий писк и вибрация. */
    fun beepListen() {
        tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
        vibrate(60)
    }

    /** Сигнал «услышал»: другой звук, чтобы было понятно, что команда принята. */
    fun beepHeard() {
        tone?.startTone(ToneGenerator.TONE_PROP_ACK, 200)
        vibrate(120)
    }

    @Suppress("DEPRECATION")
    private fun vibrate(ms: Long) {
        val v = ctx.getSystemService(Vibrator::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            v.vibrate(ms)
        }
    }
}
