package com.smarttextreader.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var preview: PreviewView
    private lateinit var overlay: RoiOverlay
    private lateinit var status: TextView
    private lateinit var toggle: Button
    private lateinit var prefs: android.content.SharedPreferences
    private var provider: ProcessCameraProvider? = null
    private var reading = false
    private var lang = 0
    private var speed = 5
    private var roiW = 90
    private var roiH = 48
    private var roiX = 50
    private var roiY = 50
    private var interval = 8
    private var stable = 2
    private var testTts: TextToSpeech? = null

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) bindPreview() else status.text = "Нужен доступ к камере"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("reader_settings", MODE_PRIVATE)
        loadSettings()
        buildUi()
        reading = prefs.getBoolean("service_active", false)
        updateButton()
        if (reading) status.text = "Фоновое чтение уже работает"
        else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) bindPreview()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun loadSettings() {
        lang = prefs.getInt("language", 0).coerceIn(0, 3)
        speed = prefs.getInt("speed", 5).coerceIn(0, 15)
        roiW = prefs.getInt("roi_w", 90).coerceIn(40, 100)
        roiH = prefs.getInt("roi_h", 48).coerceIn(20, 90)
        roiX = prefs.getInt("roi_x", 50).coerceIn(0, 100)
        roiY = prefs.getInt("roi_y", 50).coerceIn(0, 100)
        interval = prefs.getInt("interval", 8).coerceIn(3, 20)
        stable = prefs.getInt("stable", 2).coerceIn(2, 5)
    }

    private fun save(key: String, value: Int) = prefs.edit().putInt(key, value).apply()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(0xFF101820.toInt())
        }
        root.addView(TextView(this).apply {
            text = "SMART TEXT READER"
            textSize = 22f
            setTextColor(-1)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, dp(48)))

        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        overlay = RoiOverlay()
        val cameraBox = FrameLayout(this)
        preview.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        overlay.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        cameraBox.addView(preview)
        cameraBox.addView(overlay)
        root.addView(cameraBox, LinearLayout.LayoutParams(-1, dp(230)))
        status = TextView(this).apply {
            text = "Подготовка камеры…"
            textSize = 14f
            setTextColor(0xFF75D6A6.toInt())
            setPadding(0, dp(10), 0, dp(8))
        }
        root.addView(status)

        toggle = Button(this).apply { text = "НАЧАТЬ ЧТЕНИЕ"; setOnClickListener { toggleService() } }
        root.addView(toggle, LinearLayout.LayoutParams(-1, dp(52)))

        root.addView(Button(this).apply {
            text = "ПРОВЕРИТЬ ГОЛОС"
            setOnClickListener { testVoice() }
        }, LinearLayout.LayoutParams(-1, dp(48)))

        root.addView(label("Язык распознавания"))
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Авто: УКР + РУС + ENG", "Українська", "Русский", "English"))
        spinner.setSelection(lang, false)
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                lang = position
                save("language", position)
            }
        }
        root.addView(spinner)

        slider(root, "Скорость речи", speed, 0, 15) { speed = it; save("speed", it) }
        slider(root, "Ширина области", roiW, 40, 100) { roiW = it; save("roi_w", it); overlay.invalidate() }
        slider(root, "Высота области", roiH, 20, 90) { roiH = it; save("roi_h", it); overlay.invalidate() }
        slider(root, "Положение по горизонтали", roiX, 0, 100) { roiX = it; save("roi_x", it); overlay.invalidate() }
        slider(root, "Положение по вертикали", roiY, 0, 100) { roiY = it; save("roi_y", it); overlay.invalidate() }
        slider(root, "Интервал проверки (× 0,1 сек)", interval, 3, 20) { interval = it; save("interval", it) }
        slider(root, "Подтверждений нового текста", stable, 2, 5) { stable = it; save("stable", it) }

        root.addView(TextView(this).apply {
            text = "Закрепите телефон напротив экрана компьютера. Рамка показывает область поиска. После запуска приложение продолжит чтение в фоновой службе."
            textSize = 12f
            setTextColor(0xFFB8C4CC.toInt())
            setPadding(0, dp(8), 0, dp(8))
        })
        setContentView(ScrollView(this).apply { isFillViewport = true; addView(root) })
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(0xFFE3EAF0.toInt())
        setPadding(0, dp(8), 0, 0)
    }

    private fun slider(root: LinearLayout, title: String, initial: Int, min: Int, max: Int, changed: (Int) -> Unit) {
        val caption = label("$title: $initial")
        root.addView(caption)
        root.addView(SeekBar(this).apply {
            this.max = max - min
            progress = initial - min
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = min + progress
                    caption.text = "$title: $v"
                    changed(v)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        })
    }

    private fun testVoice() {
        status.text = "Проверяю голосовой движок Android…"
        val speakTest: (TextToSpeech) -> Unit = { engine ->
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            val preferred = when (lang) {
                1 -> Locale("uk", "UA")
                2 -> Locale("ru", "RU")
                3 -> Locale.US
                else -> Locale.getDefault()
            }
            var languageResult = engine.setLanguage(preferred)
            if (languageResult < TextToSpeech.LANG_AVAILABLE) languageResult = engine.setLanguage(Locale("ru", "RU"))
            if (languageResult < TextToSpeech.LANG_AVAILABLE) languageResult = engine.setLanguage(Locale.US)
            if (languageResult < TextToSpeech.LANG_AVAILABLE) {
                status.text = "Голос для русского/украинского/английского не установлен. Откройте настройки Text-to-Speech Android и загрузите голос."
                return@speakTest
            }
            engine.setSpeechRate(0.9f)
            val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
            val result = engine.speak("Проверка звука. Smart Text Reader готов читать текст.", TextToSpeech.QUEUE_FLUSH, params, "smart-reader-test")
            status.text = if (result == TextToSpeech.SUCCESS) "Голосовой движок запущен. Если звука нет, проверьте громкость мультимедиа." else "Android не смог запустить озвучивание. Проверьте настройки Text-to-Speech."
        }
        if (testTts != null) {
            speakTest(testTts!!)
        } else {
            testTts = TextToSpeech(this) { result ->
                runOnUiThread {
                    val engine = testTts
                    if (result == TextToSpeech.SUCCESS && engine != null) speakTest(engine)
                    else status.text = "Не удалось запустить движок озвучивания Android."
                }
            }
        }
    }

    private fun toggleService() {
        if (reading) {
            stopService(Intent(this, CameraReaderService::class.java).setAction(CameraReaderService.ACTION_STOP))
            CameraReaderService.previewSurfaceProvider = null
            reading = false
            prefs.edit().putBoolean("service_active", false).apply()
            updateButton()
            bindPreview()
            status.text = "Чтение остановлено"
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        try {
            // The service takes over the camera but keeps this PreviewView surface alive.
            CameraReaderService.previewSurfaceProvider = preview.surfaceProvider
            provider?.unbindAll()
            val i = Intent(this, CameraReaderService::class.java).apply {
                putExtra(CameraReaderService.EXTRA_LANG, languageCode())
                putExtra(CameraReaderService.EXTRA_RATE, 0.5f + speed * 0.1f)
                putExtra(CameraReaderService.EXTRA_ROI_W, roiW)
                putExtra(CameraReaderService.EXTRA_ROI_H, roiH)
                putExtra(CameraReaderService.EXTRA_ROI_X, roiX)
                putExtra(CameraReaderService.EXTRA_ROI_Y, roiY)
                putExtra(CameraReaderService.EXTRA_INTERVAL, interval * 100L)
                putExtra(CameraReaderService.EXTRA_STABLE, stable)
            }
            ContextCompat.startForegroundService(this, i)
            reading = true
            prefs.edit().putBoolean("service_active", true).apply()
            updateButton()
            status.text = "Камера наблюдает за экраном. Текст читается по очереди."
        } catch (e: Exception) {
            status.text = "Не удалось запустить службу: " + e.localizedMessage
            bindPreview()
        }
    }

    private fun languageCode() = when (lang) {
        1 -> "ukr"
        2 -> "rus"
        3 -> "eng"
        else -> "ukr+rus+eng"
    }

    private fun updateButton() {
        toggle.text = if (reading) "ОСТАНОВИТЬ ЧТЕНИЕ" else "НАЧАТЬ ЧТЕНИЕ"
    }

    private fun bindPreview() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                provider = future.get()
                val useCase = Preview.Builder().build()
                useCase.setSurfaceProvider(preview.surfaceProvider)
                provider?.unbindAll()
                provider?.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, useCase)
                status.text = "Камера готова. Настройте рамку и запустите чтение."
            } catch (e: Exception) {
                status.text = "Ошибка камеры: " + e.localizedMessage
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onResume() {
        super.onResume()
        if (::toggle.isInitialized) {
            reading = prefs.getBoolean("service_active", reading)
            updateButton()
        }
    }

    override fun onDestroy() {
        if (!reading) provider?.unbindAll()
        testTts?.stop()
        testTts?.shutdown()
        testTts = null
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private inner class RoiOverlay : View(this@MainActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF55E39B.toInt()
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width * roiW / 100f
            val h = height * roiH / 100f
            val cx = width * roiX / 100f
            val cy = height * roiY / 100f
            val l = (cx - w / 2f).coerceIn(0f, (width - w).coerceAtLeast(0f))
            val t = (cy - h / 2f).coerceIn(0f, (height - h).coerceAtLeast(0f))
            canvas.drawRect(l, t, l + w, t + h, paint)
        }
    }
}
