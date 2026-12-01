package com.smarttextreader.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.AudioAttributes
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.android.gms.tasks.Task
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentifier
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class CameraReaderService : LifecycleService(), TextToSpeech.OnInitListener {
    companion object {
        const val ACTION_STOP = "com.smarttextreader.app.STOP_READER"
        const val EXTRA_LANG = "ocr_lang"
        const val EXTRA_RATE = "speech_rate"
        const val EXTRA_ROI_W = "roi_w"
        const val EXTRA_ROI_H = "roi_h"
        const val EXTRA_ROI_X = "roi_x"
        const val EXTRA_ROI_Y = "roi_y"
        const val EXTRA_INTERVAL = "scan_interval"
        const val EXTRA_STABLE = "stable_frames"
        const val EXTRA_TARGET_LANG = "target_language"
        const val EXTRA_VOICE = "voice_name"
        @Volatile var previewSurfaceProvider: Preview.SurfaceProvider? = null
        @Volatile var translationListener: ((String) -> Unit)? = null
        @Volatile var statusListener: ((String) -> Unit)? = null
        private const val CHANNEL = "smart_reader"
        private const val NOTIFICATION = 7412
    }

    private val setupExecutor = Executors.newSingleThreadExecutor()
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(false)
    private val queue = ArrayDeque<String>()
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speaking = false
    private var tess: TessBaseAPI? = null
    private var camera: ProcessCameraProvider? = null
    private var languageIdentifier: LanguageIdentifier? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastFrame = 0L
    private var analyzedFrames = 0
    private var lastOcrStatusAt = 0L
    private var candidate = ""
    private var candidateCount = 0
    private var emptyCount = 0
    private var lastRead = ""
    private var lastTranslationRequest = ""
    private var translationGeneration = 0
    private var roiW = 90
    private var roiH = 48
    private var roiX = 50
    private var roiY = 50
    private var interval = 800L
    private var stable = 2
    private var lang = "ukr+rus+eng"
    private var targetLanguage = "ru"
    private var selectedVoiceName = ""
    private var rate = 1f

    override fun onCreate() {
        super.onCreate()
        createChannel()
        languageIdentifier = LanguageIdentification.getClient()
        tts = TextToSpeech(this, this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopReader()
            return Service.START_NOT_STICKY
        }
        lang = intent?.getStringExtra(EXTRA_LANG) ?: lang
        rate = intent?.getFloatExtra(EXTRA_RATE, rate)?.coerceIn(0.5f, 2f) ?: rate
        roiW = intent?.getIntExtra(EXTRA_ROI_W, roiW)?.coerceIn(40, 100) ?: roiW
        roiH = intent?.getIntExtra(EXTRA_ROI_H, roiH)?.coerceIn(20, 90) ?: roiH
        roiX = intent?.getIntExtra(EXTRA_ROI_X, roiX)?.coerceIn(0, 100) ?: roiX
        roiY = intent?.getIntExtra(EXTRA_ROI_Y, roiY)?.coerceIn(0, 100) ?: roiY
        interval = intent?.getLongExtra(EXTRA_INTERVAL, interval)?.coerceIn(300L, 2000L) ?: interval
        stable = intent?.getIntExtra(EXTRA_STABLE, stable)?.coerceIn(2, 5) ?: stable
        targetLanguage = intent?.getStringExtra(EXTRA_TARGET_LANG) ?: targetLanguage
        selectedVoiceName = intent?.getStringExtra(EXTRA_VOICE) ?: selectedVoiceName

        startAsForeground()
        getSharedPreferences("reader_settings", MODE_PRIVATE).edit().putBoolean("service_active", true).apply()
        if (active.compareAndSet(false, true)) {
            acquireWakeLock()
            setupExecutor.execute { prepareOcr() }
        }
        return Service.START_NOT_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "Камера и чтение текста", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun startAsForeground() {
        val stop = Intent(this, CameraReaderService::class.java).setAction(ACTION_STOP)
        val pending = PendingIntent.getService(this, 2, stop, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Smart Text Reader работает")
            .setContentText("Ожидание текста для перевода")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Остановить", pending)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        else startForeground(NOTIFICATION, n)
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartTextReader:Camera").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun prepareOcr() {
        try {
            notify("Этап 1/3: загружаю модели распознавания. Первый запуск может занять несколько минут…")
            val dir = File(filesDir, "tesseract")
            val data = File(dir, "tessdata")
            if (!data.exists() && !data.mkdirs()) error("Не удалось создать каталог OCR")
            lang.split("+").forEach { code ->
                val model = File(data, "$code.traineddata")
                if (!model.exists() || model.length() < 100_000L) {
                    notify("Загружаю OCR-модель: $code…")
                    val tempModel = File(data, "$code.traineddata.download")
                    val connection = URL("https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main/$code.traineddata")
                        .openConnection() as HttpURLConnection
                    connection.connectTimeout = 30000
                    connection.readTimeout = 90000
                    try {
                        connection.connect()
                        if (connection.responseCode !in 200..299) error("Не удалось загрузить OCR-модель $code: HTTP ${connection.responseCode}")
                        connection.inputStream.use { input -> tempModel.outputStream().use { output -> input.copyTo(output) } }
                        if (tempModel.length() < 100_000L) error("OCR-модель $code загрузилась не полностью")
                        if (model.exists()) model.delete()
                        if (!tempModel.renameTo(model)) error("Не удалось сохранить OCR-модель $code")
                    } finally { connection.disconnect(); if (tempModel.exists()) tempModel.delete() }
                }
            }
            val api = TessBaseAPI()
            if (!api.init(dir.absolutePath, lang)) error("OCR не смог загрузить языки")
            tess = api
            notify("Этап 2/3: OCR готов. Загружаю модели перевода…")
            prepareTranslationModels()
            notify("Этап 3/3: языковые модели готовы. Запускаю камеру…")
            startCamera()
        } catch (e: Exception) {
            notify("Ошибка OCR: " + (e.localizedMessage ?: "проверьте интернет"))
            stopSelf()
        }
    }

    private fun prepareTranslationModels() {
        val target = when (targetLanguage) {
            "uk" -> TranslateLanguage.UKRAINIAN
            "en" -> TranslateLanguage.ENGLISH
            else -> TranslateLanguage.RUSSIAN
        }
        val sources = when (lang) {
            "ukr" -> listOf(TranslateLanguage.UKRAINIAN)
            "rus" -> listOf(TranslateLanguage.RUSSIAN)
            "eng" -> listOf(TranslateLanguage.ENGLISH)
            else -> listOf(TranslateLanguage.UKRAINIAN, TranslateLanguage.RUSSIAN, TranslateLanguage.ENGLISH)
        }.filter { it != target }
        sources.forEach { source ->
            notify("Загружаю модель перевода: $source → $target…")
            val translator = Translation.getClient(
                TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build()
            )
            try {
                com.google.android.gms.tasks.Tasks.await(
                    translator.downloadModelIfNeeded(DownloadConditions.Builder().build()),
                    3, java.util.concurrent.TimeUnit.MINUTES
                )
            } finally { translator.close() }
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                camera = future.get()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(cameraExecutor) { analyze(it) }
                val previewUseCase = Preview.Builder().build()
                val surface = previewSurfaceProvider
                if (surface != null) previewUseCase.setSurfaceProvider(surface)
                camera?.unbindAll()
                if (surface != null) {
                    camera?.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, previewUseCase, analysis)
                    notify("Камера активна. Перевожу текст на экран.")
                } else {
                    camera?.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                    notify("Распознавание активно.")
                }
            } catch (e: Exception) {
                notify("Ошибка камеры: " + (e.localizedMessage ?: "неизвестно"))
                stopSelf()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(image: ImageProxy) {
        try {
            if (!active.get() || tess == null) return
            val now = System.currentTimeMillis()
            if (now - lastFrame < interval) return
            lastFrame = now
            analyzedFrames++
            if (analyzedFrames == 1) notify("Камера получает изображение. Проверяю текст в выбранной области…")
            var bitmap = image.toBitmap()
            if (image.imageInfo.rotationDegrees != 0) {
                val matrix = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
                val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                if (rotated !== bitmap) bitmap.recycle()
                bitmap = rotated
            }
            val cw = (bitmap.width * roiW / 100f).toInt().coerceIn(1, bitmap.width)
            val ch = (bitmap.height * roiH / 100f).toInt().coerceIn(1, bitmap.height)
            val left = (bitmap.width * roiX / 100f - cw / 2f).toInt().coerceIn(0, bitmap.width - cw)
            val top = (bitmap.height * roiY / 100f - ch / 2f).toInt().coerceIn(0, bitmap.height - ch)
            val crop = Bitmap.createBitmap(bitmap, left, top, cw, ch)
            val text = try {
                tess?.setImage(crop)
                tess?.utF8Text.orEmpty().trim().replace(Regex("\\s+"), " ")
            } finally {
                if (!crop.isRecycled) crop.recycle()
                if (!bitmap.isRecycled) bitmap.recycle()
            }
            if (text.length < 2) {
                emptyCount++
                if (now - lastOcrStatusAt > 3500L) {
                    lastOcrStatusAt = now
                    notify("Камера работает, но текст не найден. Расширьте зелёную область и наведите её на строки текста.")
                }
                if (emptyCount >= 3) {
                    candidate = ""
                    candidateCount = 0
                    lastRead = ""
                    lastTranslationRequest = ""
                    translationListener?.let { listener -> main.post { listener("") } }
                }
                return
            }
            emptyCount = 0
            if (now - lastOcrStatusAt > 2500L && candidateCount == 0) {
                lastOcrStatusAt = now
                notify("Найден текст: ${text.length} символов. Проверяю устойчивость распознавания…")
            }
            // OCR can return slightly different characters on adjacent frames.
            // Treat near-identical frames as the same text instead of waiting forever
            // for a byte-for-byte identical OCR result.
            if (candidate.isNotEmpty() && textSimilarity(candidate, text) >= 0.82) {
                candidateCount++
            } else {
                candidate = text
                candidateCount = 1
            }

            if (candidateCount >= stable) {
                if (lastRead.isBlank() || textSimilarity(lastRead, text) < 0.97) {
                    lastRead = text
                    notify("Текст стабилен (${candidateCount}/${stable}). Запускаю перевод…")
                    translateText(text)
                } else {
                    notify("Текст стабилен. Перевод уже показан, жду новые строки…")
                }
            } else {
                notify("Стабилизирую распознавание: ${candidateCount}/${stable}. Текст найден, готовлю перевод…")
            }
        } catch (e: Exception) {
            notify("Ошибка распознавания: " + (e.localizedMessage ?: e.javaClass.simpleName))
        } finally {
            image.close()
        }
    }

    // Normalized Levenshtein similarity: 1.0 means identical strings.
    // Two rolling rows keep memory usage low for long screen captures.
    private fun textSimilarity(first: String, second: String): Double {
        if (first == second) return 1.0
        if (first.isEmpty() || second.isEmpty()) return 0.0
        val a = first.lowercase(Locale.ROOT)
        val b = second.lowercase(Locale.ROOT)
        val maxLength = maxOf(a.length, b.length)
        if (kotlin.math.abs(a.length - b.length) > maxLength * 0.18) return 0.0

        var shorter = a
        var longer = b
        if (shorter.length > longer.length) {
            shorter = b
            longer = a
        }
        var previous = IntArray(shorter.length + 1) { it }
        var current = IntArray(shorter.length + 1)
        for (i in 1..longer.length) {
            current[0] = i
            for (j in 1..shorter.length) {
                val cost = if (longer[i - 1] == shorter[j - 1]) 0 else 1
                current[j] = minOf(
                    current[j - 1] + 1,
                    previous[j] + 1,
                    previous[j - 1] + cost
                )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return 1.0 - previous[shorter.length].toDouble() / maxLength
    }

    private fun translateText(sourceText: String) {
        if (sourceText == lastTranslationRequest) return
        lastTranslationRequest = sourceText
        val generation = ++translationGeneration
        notify("Определяю язык текста…")
        val identifier = languageIdentifier ?: return
        identifier.identifyLanguage(sourceText)
            .addOnSuccessListener { detected ->
                if (generation != translationGeneration) return@addOnSuccessListener
                val detectedLanguage = TranslateLanguage.fromLanguageTag(detected)
                val target = when (targetLanguage) {
                    "uk" -> TranslateLanguage.UKRAINIAN
                    "en" -> TranslateLanguage.ENGLISH
                    else -> TranslateLanguage.RUSSIAN
                }
                val fallbackSource = when (lang) {
                    "ukr" -> TranslateLanguage.UKRAINIAN
                    "rus" -> TranslateLanguage.RUSSIAN
                    "eng" -> TranslateLanguage.ENGLISH
                    else -> listOf(TranslateLanguage.UKRAINIAN, TranslateLanguage.RUSSIAN, TranslateLanguage.ENGLISH)
                        .first { it != target }
                }
                val sourceLanguage = detectedLanguage ?: fallbackSource
                if (sourceLanguage == target) {
                    publishTranslation(sourceText, generation)
                    return@addOnSuccessListener
                }
                translateWithSource(sourceText, sourceLanguage, target, generation)
            }
            .addOnFailureListener { error ->
                if (generation == translationGeneration) {
                    lastTranslationRequest = ""
                    notify("Не удалось определить язык: " + (error.localizedMessage ?: "ошибка") + ". Повторю попытку при следующем кадре.")
                }
            }
    }

    private fun translateWithSource(sourceText: String, sourceLanguage: String, target: String, generation: Int) {
        val translator = Translation.getClient(
            TranslatorOptions.Builder().setSourceLanguage(sourceLanguage).setTargetLanguage(target).build()
        )
        notify("Перевожу распознанный текст…")
        translator.translate(sourceText)
            .addOnSuccessListener { translated ->
                publishTranslation(translated, generation)
                translator.close()
            }
            .addOnFailureListener { error ->
                translator.close()
                if (generation == translationGeneration) {
                    lastTranslationRequest = ""
                    notify("Ошибка перевода: " + (error.localizedMessage ?: "не удалось перевести текст") + ". Повторю попытку при следующем распознавании.")
                }
            }
    }

    private fun publishTranslation(translated: String, generation: Int) {
        if (generation != translationGeneration || translated.isBlank()) return
        main.post {
            translationListener?.invoke(translated)
            notify("Перевод готов. Озвучиваю…")
            enqueueSpeech(translated)
        }
    }

    private fun enqueueSpeech(text: String) {
        synchronized(queue) {
            if (queue.lastOrNull() == text || queue.size >= 30) return
            queue.addLast(text)
        }
        speakNext()
    }

    private fun speakNext() {
        main.post {
            val next = synchronized(queue) {
                if (!ttsReady || speaking || queue.isEmpty()) null
                else queue.removeFirst().also { speaking = true }
            } ?: return@post
            val locale = when (targetLanguage) {
                "uk" -> Locale("uk", "UA")
                "en" -> Locale.US
                else -> Locale("ru", "RU")
            }
            val selected = tts?.voices?.firstOrNull { it.name == selectedVoiceName }
            if (selected != null) {
                tts?.voice = selected
            } else {
                val languageStatus = tts?.setLanguage(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED
                if (languageStatus < TextToSpeech.LANG_AVAILABLE) {
                    synchronized(queue) { speaking = false }
                    notify("Нет установленного голоса для выбранного языка. Установите его в настройках Android.")
                    return@post
                }
            }
            val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
            val id = "translated-" + System.currentTimeMillis()
            val result = tts?.speak(next, TextToSpeech.QUEUE_ADD, params, id)
            if (result != TextToSpeech.SUCCESS) {
                synchronized(queue) { speaking = false }
                notify("Не удалось запустить озвучивание перевода. Проверьте голосовой движок.")
                speakNext()
            }
        }
    }

    override fun onInit(result: Int) {
        if (result != TextToSpeech.SUCCESS) {
            notify("Не удалось запустить синтез речи Android.")
            return
        }
        ttsReady = true
        tts?.setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        tts?.setSpeechRate(rate)
        val locale = when (targetLanguage) {
            "uk" -> Locale("uk", "UA")
            "en" -> Locale.US
            else -> Locale("ru", "RU")
        }
        val selected = tts?.voices?.firstOrNull { it.name == selectedVoiceName && it.locale.language == targetLanguage }
        if (selected != null) {
            tts?.voice = selected
            notify("Голос готов: ${selected.name}")
        } else {
            val languageStatus = tts?.setLanguage(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED
            if (languageStatus < TextToSpeech.LANG_AVAILABLE) {
                notify("Нет установленного голоса для выбранного языка. Нажмите «Установить голоса Android» и загрузите язык.")
            } else {
                notify("Голосовой движок готов. Жду перевод.")
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                main.post { synchronized(queue) { speaking = false }; speakNext() }
            }
            override fun onError(utteranceId: String?) {
                main.post {
                    synchronized(queue) { speaking = false }
                    notify("Ошибка произношения перевода. Проверьте установленный голос.")
                    speakNext()
                }
            }
            override fun onError(utteranceId: String?, errorCode: Int) {
                main.post {
                    synchronized(queue) { speaking = false }
                    notify("Ошибка TTS, код $errorCode.")
                    speakNext()
                }
            }
        })
        speakNext()
    }

    private fun notify(message: String) {
        main.post {
            statusListener?.invoke(message)
            val n = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Smart Text Reader")
                .setContentText(message.take(110))
                .setOngoing(true)
                .build()
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, n)
        }
    }

    private fun stopReader() {
        active.set(false)
        translationGeneration++
        synchronized(queue) { queue.clear(); speaking = false }
        tts?.stop()
        translationListener?.invoke("")
        getSharedPreferences("reader_settings", MODE_PRIVATE).edit().putBoolean("service_active", false).apply()
        stopSelf()
    }

    override fun onDestroy() {
        active.set(false)
        translationGeneration++
        cameraExecutor.shutdown()
        setupExecutor.shutdown()
        try { tess?.recycle() } catch (_: Exception) {}
        tess = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        try { camera?.unbindAll() } catch (_: Exception) {}
        try { languageIdentifier?.close() } catch (_: Exception) {}
        languageIdentifier = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = null
        getSharedPreferences("reader_settings", MODE_PRIVATE).edit().putBoolean("service_active", false).apply()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)
}
