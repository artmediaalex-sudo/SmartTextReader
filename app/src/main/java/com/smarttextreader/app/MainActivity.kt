package com.smarttextreader.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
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
    private lateinit var voiceSpinner: Spinner
    private lateinit var targetSpinner: Spinner
    private lateinit var prefs: android.content.SharedPreferences
    private var provider: ProcessCameraProvider? = null
    private var reading = false
    private var lang = 0
    private var targetLang = "ru"
    private var speed = 5
    private var roiW = 90
    private var roiH = 48
    private var roiX = 50
    private var roiY = 50
    private var interval = 8
    private var stable = 2
    private var voiceEngine: TextToSpeech? = null
    private var voiceList: List<Voice> = emptyList()
    private var voiceListReady = false

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) bindPreview() else status.text = "Нужен доступ к камере"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemBars()
        prefs = getSharedPreferences("reader_settings", MODE_PRIVATE)
        loadSettings()
        buildUi()
        reading = prefs.getBoolean("service_active", false)
        updateButton()
        CameraReaderService.translationListener = { translated -> runOnUiThread { overlay.setTranslatedText(translated) } }
        CameraReaderService.statusListener = { message -> runOnUiThread { status.text = message } }
        if (reading) status.text = "Фоновое чтение уже работает"
        else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) bindPreview()
        else cameraPermission.launch(Manifest.permission.CAMERA)
        loadAvailableVoices()
    }

    private fun hideSystemBars() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun loadSettings() {
        lang = prefs.getInt("language", 0).coerceIn(0, 3)
        targetLang = prefs.getString("target_language", "ru") ?: "ru"
        speed = prefs.getInt("speed", 5).coerceIn(0, 15)
        roiW = prefs.getInt("roi_w", 90).coerceIn(40, 100)
        roiH = prefs.getInt("roi_h", 75).coerceIn(20, 90)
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
        cameraBox.addView(preview, FrameLayout.LayoutParams(-1, -1))
        cameraBox.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        root.addView(cameraBox, LinearLayout.LayoutParams(-1, dp(250)))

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
        root.addView(Button(this).apply {
            text = "УСТАНОВИТЬ ГОЛОСА ANDROID"
            setOnClickListener {
                try {
                    startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
                } catch (e: Exception) {
                    status.text = "Не удалось открыть установку голосов Android: ${e.localizedMessage}"
                }
            }
        }, LinearLayout.LayoutParams(-1, dp(48)))

        root.addView(label("Язык распознавания"))
        val recognitionSpinner = Spinner(this)
        recognitionSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Авто: УКР + РУС + ENG", "Українська", "Русский", "English"))
        recognitionSpinner.setSelection(lang, false)
        recognitionSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                lang = position
                save("language", position)
            }
        }
        root.addView(recognitionSpinner)

        root.addView(label("Язык перевода"))
        targetSpinner = Spinner(this)
        targetSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Русский", "Українська", "English"))
        targetSpinner.setSelection(listOf("ru", "uk", "en").indexOf(targetLang).coerceAtLeast(0), false)
        targetSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                targetLang = listOf("ru", "uk", "en")[position]
                prefs.edit().putString("target_language", targetLang).apply()
                loadAvailableVoices()
            }
        }
        root.addView(targetSpinner)

        root.addView(label("Голос озвучивания"))
        voiceSpinner = Spinner(this)
        voiceSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Загрузка голосов Android…"))
        voiceSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (voiceListReady && position in voiceList.indices) {
                    prefs.edit().putString("voice_name", voiceList[position].name).apply()
                }
            }
        }
        root.addView(voiceSpinner)

        slider(root, "Скорость речи", speed, 0, 15) { speed = it; save("speed", it) }
        slider(root, "Ширина области", roiW, 40, 100) { roiW = it; save("roi_w", it); overlay.invalidate() }
        slider(root, "Высота области", roiH, 20, 90) { roiH = it; save("roi_h", it); overlay.invalidate() }
        slider(root, "Положение по горизонтали", roiX, 0, 100) { roiX = it; save("roi_x", it); overlay.invalidate() }
        slider(root, "Положение по вертикали", roiY, 0, 100) { roiY = it; save("roi_y", it); overlay.invalidate() }
        slider(root, "Интервал проверки (× 0,1 сек)", interval, 3, 20) { interval = it; save("interval", it) }
        slider(root, "Подтверждений нового текста", stable, 2, 5) { stable = it; save("stable", it) }

        root.addView(TextView(this).apply {
            text = "Закрепите телефон напротив экрана компьютера. Приложение распознаёт текст, переводит его и показывает только перевод поверх исходной области. Перевод озвучивается выбранным голосом."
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

    private fun loadAvailableVoices() {
        voiceListReady = false
        if (voiceEngine == null) {
            voiceEngine = TextToSpeech(this) { result ->
                runOnUiThread {
                    if (result == TextToSpeech.SUCCESS) populateVoices() else voiceSpinner.adapter =
                        ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("TTS недоступен"))
                }
            }
        } else populateVoices()
    }

    private fun populateVoices() {
        val engine = voiceEngine ?: return
        val language = targetLang
        voiceList = engine.voices
            .filter { it.locale.language == language }
            .sortedWith(compareBy<Voice>({ it.isNetworkConnectionRequired }, { -it.quality }, { it.name }))
        if (voiceList.isEmpty()) {
            voiceSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                listOf("Нет голосов для выбранного языка"))
            status.text = "Установите голос для выбранного языка в настройках Android → Преобразование текста в речь."
            return
        }
        voiceSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            voiceList.map { voice ->
                val gender = when {
                    voice.name.contains("female", true) -> "женский"
                    voice.name.contains("male", true) -> "мужской"
                    else -> "голос"
                }
                "$gender · ${voice.locale.displayName} · ${voice.name}" +
                    if (voice.isNetworkConnectionRequired) " · онлайн" else " · офлайн"
            })
        val saved = prefs.getString("voice_name", null)
        val selected = voiceList.indexOfFirst { it.name == saved }.let { if (it >= 0) it else 0 }
        voiceSpinner.setSelection(selected, false)
        prefs.edit().putString("voice_name", voiceList[selected].name).apply()
        voiceListReady = true
    }

    private fun testVoice() {
        val engine = voiceEngine
        if (engine == null) {
            status.text = "Голосовой движок ещё загружается. Попробуйте через секунду."
            loadAvailableVoices()
            return
        }
        val voice = voiceList.getOrNull(voiceSpinner.selectedItemPosition)
        if (voice != null) {
            engine.voice = voice
        } else {
            val locale = when (targetLang) {
                "uk" -> java.util.Locale("uk", "UA")
                "en" -> java.util.Locale.US
                else -> java.util.Locale("ru", "RU")
            }
            val languageStatus = engine.setLanguage(locale)
            if (languageStatus < TextToSpeech.LANG_AVAILABLE) {
                status.text = "Для выбранного языка нет голосовых данных. Нажмите «Установить голоса Android»."
                return
            }
        }
        engine.setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        engine.setSpeechRate(0.5f + speed * 0.1f)
        val result = engine.speak("Проверка звука. Smart Text Reader готов читать перевод.", TextToSpeech.QUEUE_FLUSH, Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }, "smart-reader-test")
        status.text = if (result == TextToSpeech.SUCCESS) "Команда проверки отправлена голосовому движку." else "Android не смог запустить озвучивание. Проверьте Text-to-Speech."
    }

    private fun toggleService() {
        if (reading) {
            stopService(Intent(this, CameraReaderService::class.java).setAction(CameraReaderService.ACTION_STOP))
            CameraReaderService.previewSurfaceProvider = null
            CameraReaderService.translationListener = null
            CameraReaderService.statusListener = null
            reading = false
            prefs.edit().putBoolean("service_active", false).apply()
            overlay.setTranslatedText("")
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
            CameraReaderService.previewSurfaceProvider = preview.surfaceProvider
            CameraReaderService.translationListener = { translated -> runOnUiThread { overlay.setTranslatedText(translated) } }
            CameraReaderService.statusListener = { message -> runOnUiThread { status.text = message } }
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
                putExtra(CameraReaderService.EXTRA_TARGET_LANG, targetLang)
                putExtra(CameraReaderService.EXTRA_VOICE, prefs.getString("voice_name", "") ?: "")
            }
            ContextCompat.startForegroundService(this, i)
            reading = true
            prefs.edit().putBoolean("service_active", true).apply()
            updateButton()
            status.text = "Распознавание и перевод запускаются…"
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
                status.text = "Камера готова. Настройте область текста и язык перевода."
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
            CameraReaderService.translationListener = { translated -> runOnUiThread { overlay.setTranslatedText(translated) } }
            CameraReaderService.statusListener = { message -> runOnUiThread { status.text = message } }
        }
    }

    override fun onDestroy() {
        if (!reading) provider?.unbindAll()
        if (!reading) {
            CameraReaderService.translationListener = null
            CameraReaderService.statusListener = null
        }
        voiceEngine?.stop()
        voiceEngine?.shutdown()
        voiceEngine = null
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private inner class RoiOverlay : View(this@MainActivity) {
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF55E39B.toInt()
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
        }
        private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xED101820.toInt() }
        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = dp(19).toFloat()
        }
        @Volatile private var translatedText = ""

        fun setTranslatedText(value: String) {
            translatedText = value
            postInvalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width * roiW / 100f
            val h = height * roiH / 100f
            val cx = width * roiX / 100f
            val cy = height * roiY / 100f
            val l = (cx - w / 2f).coerceIn(0f, (width - w).coerceAtLeast(0f))
            val t = (cy - h / 2f).coerceIn(0f, (height - h).coerceAtLeast(0f))
            val r = l + w
            val b = t + h
            canvas.drawRect(l, t, r, b, borderPaint)
            val text = translatedText
            if (text.isBlank()) return
            canvas.drawRect(l, t, r, b, backgroundPaint)
            val padding = dp(12)
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, textPaint, (w - padding * 2).toInt().coerceAtLeast(dp(40)))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(dp(2).toFloat(), 1.0f)
                .build()
            canvas.save()
            canvas.clipRect(l, t, r, b)
            canvas.translate(l + padding, t + padding)
            layout.draw(canvas)
            canvas.restore()
        }
    }
}
