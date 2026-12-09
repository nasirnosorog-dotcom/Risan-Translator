package com.silent.screentranslator

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(Dispatchers.Main + Job())
    private val translationManager = TranslationManager()

    private lateinit var tvServiceStatus: TextView
    private lateinit var btnOpenAccessibility: MaterialButton
    private lateinit var btnBattery: MaterialButton
    private lateinit var switchEnabled: MaterialSwitch
    private lateinit var spinnerSource: Spinner
    private lateinit var spinnerTarget: Spinner
    private lateinit var tvModelStatus: TextView
    private lateinit var btnDownloadModels: MaterialButton
    private lateinit var tvOpacityLabel: TextView
    private lateinit var seekOpacity: SeekBar
    private lateinit var switchDarkOverlay: MaterialSwitch
    private lateinit var switchSkipEditable: MaterialSwitch

    private var spinnerInitialized = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        btnOpenAccessibility = findViewById(R.id.btnOpenAccessibility)
        btnBattery = findViewById(R.id.btnBattery)
        switchEnabled = findViewById(R.id.switchEnabled)
        spinnerSource = findViewById(R.id.spinnerSource)
        spinnerTarget = findViewById(R.id.spinnerTarget)
        tvModelStatus = findViewById(R.id.tvModelStatus)
        btnDownloadModels = findViewById(R.id.btnDownloadModels)
        tvOpacityLabel = findViewById(R.id.tvOpacityLabel)
        seekOpacity = findViewById(R.id.seekOpacity)
        switchDarkOverlay = findViewById(R.id.switchDarkOverlay)
        switchSkipEditable = findViewById(R.id.switchSkipEditable)

        setupControls()
    }

    override fun onResume() {
        super.onResume()
        refreshServiceStatus()
        refreshModelStatus()
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
        translationManager.close()
    }

    private fun setupControls() {
        btnOpenAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnBattery.setOnClickListener {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "Ограничения батареи уже отключены", Toast.LENGTH_SHORT).show()
            } else {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }

        switchEnabled.isChecked = Prefs.isEnabled(this)
        switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            Prefs.setEnabled(this, isChecked)
        }

        val labels = TranslationManager.SUPPORTED_LANGUAGES.map { it.label }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        spinnerSource.adapter = adapter
        spinnerTarget.adapter = adapter

        val savedSource = Prefs.getSourceLang(this)
        val savedTarget = Prefs.getTargetLang(this)
        val srcIdx = TranslationManager.SUPPORTED_LANGUAGES.indexOfFirst { it.code == savedSource }.let { if (it >= 0) it else 0 }
        val tgtIdx = TranslationManager.SUPPORTED_LANGUAGES.indexOfFirst { it.code == savedTarget }.let { if (it >= 0) it else 1 }

        spinnerSource.setSelection(srcIdx, false)
        spinnerTarget.setSelection(tgtIdx, false)

        val listener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!spinnerInitialized) return
                val src = TranslationManager.SUPPORTED_LANGUAGES[spinnerSource.selectedItemPosition].code
                val tgt = TranslationManager.SUPPORTED_LANGUAGES[spinnerTarget.selectedItemPosition].code
                Prefs.setSourceLang(this@MainActivity, src)
                Prefs.setTargetLang(this@MainActivity, tgt)
                refreshModelStatus()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        spinnerSource.onItemSelectedListener = listener
        spinnerTarget.onItemSelectedListener = listener
        spinnerSource.post { spinnerInitialized = true }

        btnDownloadModels.setOnClickListener {
            val src = Prefs.getSourceLang(this)
            val tgt = Prefs.getTargetLang(this)
            if (src == tgt) {
                Toast.makeText(this, "Выберите два разных языка", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnDownloadModels.isEnabled = false
            tvModelStatus.text = "Загрузка моделей (~30 МБ)..."
            uiScope.launch {
                translationManager.configure(src, tgt)
                val ok = translationManager.ensureModelDownloaded()
                btnDownloadModels.isEnabled = true
                if (ok) {
                    tvModelStatus.text = "Статус моделей: Загружены (офлайн готов)"
                    Toast.makeText(this@MainActivity, "Модели успешно скачаны!", Toast.LENGTH_SHORT).show()
                } else {
                    tvModelStatus.text = "Ошибка загрузки — проверьте интернет"
                }
            }
        }

        val savedOpacity = Prefs.getOpacityPercent(this)
        seekOpacity.progress = savedOpacity - 50
        tvOpacityLabel.text = "Непрозрачность подложки: $savedOpacity%"
        seekOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = 50 + progress
                tvOpacityLabel.text = "Непрозрачность подложки: $pct%"
                if (fromUser) Prefs.setOpacityPercent(this@MainActivity, pct)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        switchDarkOverlay.isChecked = Prefs.isDarkOverlay(this)
        switchDarkOverlay.setOnCheckedChangeListener { _, isChecked ->
            Prefs.setDarkOverlay(this, isChecked)
        }

        switchSkipEditable.isChecked = Prefs.isSkipEditable(this)
        switchSkipEditable.setOnCheckedChangeListener { _, isChecked ->
            Prefs.setSkipEditable(this, isChecked)
        }
    }

    private fun refreshServiceStatus() {
        val enabled = isAccessibilityServiceEnabled()
        if (enabled) {
            tvServiceStatus.text = "Служба спец. возможностей: Включена"
            tvServiceStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            tvServiceStatus.text = "Служба спец. возможностей: Выключена"
            tvServiceStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
        }
    }

    private fun refreshModelStatus() {
        val src = Prefs.getSourceLang(this)
        val tgt = Prefs.getTargetLang(this)
        if (src == tgt) {
            tvModelStatus.text = "Выберите разные языки"
            return
        }
        tvModelStatus.text = "Проверка офлайн-моделей..."
        uiScope.launch {
            val ready = translationManager.areModelsDownloaded(src, tgt)
            tvModelStatus.text = if (ready) {
                "Статус моделей: Загружены (офлайн готов)"
            } else {
                "Статус моделей: Не скачаны (нажмите кнопку ниже)"
            }
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabledServices.any {
            it.resolveInfo.serviceInfo.packageName == packageName &&
                it.resolveInfo.serviceInfo.name == ScreenTranslateAccessibilityService::class.java.name
        }
    }
}
