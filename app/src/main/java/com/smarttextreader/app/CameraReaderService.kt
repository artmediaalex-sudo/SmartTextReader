package com.smarttextreader.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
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
        @Volatile var previewSurfaceProvider: Preview.SurfaceProvider? = null
        private const val CHANNEL = "smart_reader"
        private const val NOTIFICATION = 7412
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(false)
    private val queue = ArrayDeque<String>()
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speaking = false
    private var tess: TessBaseAPI? = null
    private var camera: ProcessCameraProvider? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastFrame = 0L
    private var candidate = ""
    private var candidateCount = 0
    private var emptyCount = 0
    private var lastRead = ""
    private var lastQueued = ""
    private var roiW = 90
    private var roiH = 48
    private var roiX = 50
    private var roiY = 50
    private var interval = 800L
    private var stable = 2
    private var lang = "ukr+rus+eng"
    private var rate = 1f
    private var analyzerErrorReported = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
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

        startAsForeground()
        getSharedPreferences("reader_settings", MODE_PRIVATE).edit().putBoolean("service_active", true).apply()
        if (active.compareAndSet(false, true)) {
            acquireWakeLock()
            executor.execute { prepareOcr() }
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
            .setContentText("Ожидание нового текста на экране")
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
            notify("Первый запуск: загружаю языковые модели OCR. Это может занять несколько минут.")
            val dir = File(filesDir, "tesseract")
            val data = File(dir, "tessdata")
            if (!data.exists() && !data.mkdirs()) error("Не удалось создать каталог OCR")
            lang.split("+").forEach { code ->
                val model = File(data, "$code.traineddata")
                if (!model.exists() || model.length() < 100_000L) {
                    val connection = URL("https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main/$code.traineddata")
                        .openConnection() as HttpURLConnection
                    connection.connectTimeout = 20000
                    connection.readTimeout = 60000
                    try {
                        connection.inputStream.use { input -> model.outputStream().use { output -> input.copyTo(output) } }
                    } finally { connection.disconnect() }
                }
            }
            val api = TessBaseAPI()
            if (!api.init(dir.absolutePath, lang)) error("OCR не смог загрузить языки")
            tess = api
            notify("Языковые модели готовы. Запускаю камеру…")
            startCamera()
        } catch (e: Exception) {
            notify("Ошибка OCR: " + (e.localizedMessage ?: "проверьте интернет"))
            stopSelf()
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
                analysis.setAnalyzer(executor) { analyze(it) }

                // Bind both use cases: the preview stays live while frames are analysed.
                val previewUseCase = Preview.Builder().build()
                previewSurfaceProvider?.let { surface -> previewUseCase.setSurfaceProvider(surface) }

                camera?.unbindAll()
                val surface = previewSurfaceProvider
                if (surface != null) {
                    camera?.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, previewUseCase, analysis)
                    notify("Камера активна. Изображение и распознавание работают.")
                } else {
                    camera?.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                    notify("Распознавание активно. Для просмотра откройте приложение снова.")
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
                if (emptyCount >= 3) {
                    candidate = ""
                    candidateCount = 0
                    lastRead = ""
                    lastQueued = ""
                }
                return
            }
            emptyCount = 0
            if (text == candidate) candidateCount++ else {
                candidate = text
                candidateCount = 1
            }
            if (candidateCount >= stable && text != lastRead) {
                lastRead = text
                enqueue(text)
                notify("Новый текст найден. Читаю по очереди.")
            }
        } catch (e: Exception) {
            if (!analyzerErrorReported) {
                analyzerErrorReported = true
                notify("Ошибка распознавания: " + (e.localizedMessage ?: e.javaClass.simpleName))
            }
        } finally {
            image.close()
        }
    }

    private fun enqueue(text: String) {
        synchronized(queue) {
            if (text == lastQueued || queue.size >= 30) return
            queue.addLast(text)
            lastQueued = text
        }
        speakNext()
    }

    private fun speakNext() {
        main.post {
            val next = synchronized(queue) {
                if (!ttsReady || speaking || queue.isEmpty()) null
                else queue.removeFirst().also { speaking = true }
            } ?: return@post
            val detectedLocale = when {
                next.any { it in "іїєґІЇЄҐ" } -> Locale("uk", "UA")
                next.any { it in 'А'..'я' || it == 'Ё' || it == 'ё' } -> Locale("ru", "RU")
                else -> Locale.US
            }
            val languageStatus = tts?.setLanguage(detectedLocale)
            if (languageStatus == TextToSpeech.LANG_MISSING_DATA || languageStatus == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.getDefault())
            }
            val result = tts?.speak(next, TextToSpeech.QUEUE_ADD, null, "reader-" + System.currentTimeMillis())
            if (result == TextToSpeech.ERROR) {
                synchronized(queue) { speaking = false }
                notify("Ошибка синтеза речи. Проверьте голосовые службы Android.")
                speakNext()
            }
        }
    }

    override fun onInit(result: Int) {
        if (result != TextToSpeech.SUCCESS) {
            notify("Не удалось запустить синтез речи. Проверьте движок Text-to-Speech в настройках Android.")
            return
        }
        ttsReady = true
        tts?.setSpeechRate(rate)
        val initialLocale = when (lang) {
            "ukr" -> Locale("uk", "UA")
            "rus" -> Locale("ru", "RU")
            "eng" -> Locale.US
            else -> Locale.getDefault()
        }
        val languageStatus = tts?.setLanguage(initialLocale) ?: TextToSpeech.LANG_NOT_SUPPORTED
        if (languageStatus == TextToSpeech.LANG_MISSING_DATA || languageStatus == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts?.setLanguage(Locale("ru", "RU"))
            notify("Голос для выбранного языка не найден. Использую доступный русский голос.")
        } else {
            notify("Голосовой движок готов. Жду текст для чтения.")
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                main.post { synchronized(queue) { speaking = false }; speakNext() }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { synchronized(queue) { speaking = false }; speakNext() }
            }
        })
        speakNext()
    }

    private fun notify(message: String) {
        main.post {
            val n = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Smart Text Reader работает")
                .setContentText(message.take(110))
                .setOngoing(true)
                .build()
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, n)
        }
    }

    private fun stopReader() {
        active.set(false)
        synchronized(queue) { queue.clear(); speaking = false }
        tts?.stop()
        getSharedPreferences("reader_settings", MODE_PRIVATE).edit().putBoolean("service_active", false).apply()
        stopSelf()
    }

    override fun onDestroy() {
        active.set(false)
        try { camera?.unbindAll() } catch (_: Exception) {}
        try { tess?.recycle() } catch (_: Exception) {}
        tts?.stop()
        tts?.shutdown()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        executor.shutdownNow()
        getSharedPreferences("reader_settings", MODE_PRIVATE).edit().putBoolean("service_active", false).apply()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)
}
