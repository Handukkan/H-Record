package com.hikkiv.hrecorder

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private data class Resolution(val label: String, val width: Int, val height: Int)

    private val resolutions = listOf(
        Resolution("720 x 1632 (native, 16-aligned)", 720, 1632),
        Resolution("576 x 1312", 576, 1312),
        Resolution("480 x 1088", 480, 1088)
    )
    private val fpsOptions = listOf(60, 30)

    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var resolutionInput: MaterialAutoCompleteTextView
    private lateinit var fpsInput: MaterialAutoCompleteTextView
    private lateinit var bitrateSlider: Slider
    private lateinit var bitrateLabel: TextView
    private lateinit var gainSlider: Slider
    private lateinit var gainLabel: TextView
    private lateinit var delayInput: TextInputEditText
    private lateinit var startButton: MaterialButton
    private lateinit var stopButton: MaterialButton

    private var resIndex = 0
    private var fpsIndex = 0

    private var rootGranted = false
    private var rootChecking = false

    private val pollTask = object : Runnable {
        override fun run() {
            if (rootGranted) refreshStatus() else checkRoot()
            ui.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("hrecord", Context.MODE_PRIVATE)

        statusTitle = findViewById(R.id.statusTitle)
        statusDetail = findViewById(R.id.statusDetail)
        resolutionInput = findViewById(R.id.resolutionInput)
        fpsInput = findViewById(R.id.fpsInput)
        bitrateSlider = findViewById(R.id.bitrateSlider)
        bitrateLabel = findViewById(R.id.bitrateLabel)
        gainSlider = findViewById(R.id.gainSlider)
        gainLabel = findViewById(R.id.gainLabel)
        delayInput = findViewById(R.id.delayInput)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)

        resolutionInput.setSimpleItems(resolutions.map { it.label }.toTypedArray())
        fpsInput.setSimpleItems(fpsOptions.map { "$it fps" }.toTypedArray())
        resolutionInput.setOnItemClickListener { _, _, position, _ -> resIndex = position }
        fpsInput.setOnItemClickListener { _, _, position, _ -> fpsIndex = position }

        bitrateSlider.addOnChangeListener { _, value, _ -> updateBitrateLabel(value) }
        gainSlider.addOnChangeListener { _, value, _ -> updateGainLabel(value) }

        restorePrefs()

        startButton.setOnClickListener { onStartClicked() }
        stopButton.setOnClickListener { onStopClicked() }
    }

    override fun onResume() {
        super.onResume()
        ui.post(pollTask)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(pollTask)
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    private fun updateBitrateLabel(value: Float) {
        bitrateLabel.text = String.format(Locale.US, "Bitrate: %d Mbps (CBR)", value.toInt())
    }

    private fun updateGainLabel(value: Float) {
        gainLabel.text = String.format(Locale.US, "Gain: %.1f dB", value)
    }

    private fun restorePrefs() {
        resIndex = prefs.getInt("resIndex", 0).coerceIn(0, resolutions.size - 1)
        fpsIndex = prefs.getInt("fpsIndex", 0).coerceIn(0, fpsOptions.size - 1)
        val bitrate = prefs.getFloat("bitrateMbps", 16f).coerceIn(2f, 40f)
        val gain = prefs.getFloat("gainDb", -6f).coerceIn(-30f, 6f)
        val delay = prefs.getInt("delayMs", 15)

        resolutionInput.setText(resolutions[resIndex].label, false)
        fpsInput.setText("${fpsOptions[fpsIndex]} fps", false)
        bitrateSlider.value = bitrate
        gainSlider.value = gain
        delayInput.setText(delay.toString())
