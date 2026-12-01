package com.hikkiv.hrecorder

import android.content.Context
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private val resLabels = listOf("720 x 1632 (native, 16-aligned)", "576 x 1312", "480 x 1088")
    private val resW = listOf(720, 576, 480)
    private val resH = listOf(1632, 1312, 1088)
    private val fpsOptions = listOf(60, 30)

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val polling = AtomicBoolean(false)
    private var busy = false
    private var resIndex = 0
    private var fpsIndex = 0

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

    private val pollTask = object : Runnable {
        override fun run() {
            refreshStatus()
            ui.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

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

        resolutionInput.setSimpleItems(resLabels.toTypedArray())
        fpsInput.setSimpleItems(fpsOptions.map { "$it fps" }.toTypedArray())
        resolutionInput.setOnItemClickListener { _, _, p, _ -> resIndex = p }
        fpsInput.setOnItemClickListener { _, _, p, _ -> fpsIndex = p }
        bitrateSlider.addOnChangeListener { _, v, _ -> showBitrate(v) }
        gainSlider.addOnChangeListener { _, v, _ -> showGain(v) }

        val prefs = getSharedPreferences("hrecord", Context.MODE_PRIVATE)
        resIndex = prefs.getInt("resIndex", 0).coerceIn(0, resLabels.size - 1)
        fpsIndex = prefs.getInt("fpsIndex", 0).coerceIn(0, fpsOptions.size - 1)
        val bitrate = prefs.getFloat("bitrateMbps", 16f).coerceIn(2f, 40f)
        val gain = prefs.getFloat("gainDb", -6f).coerceIn(-30f, 6f)
        resolutionInput.setText(resLabels[resIndex], false)
        fpsInput.setText("${fpsOptions[fpsIndex]} fps", false)
        bitrateSlider.value = bitrate
        gainSlider.value = gain
        delayInput.setText(prefs.getInt("delayMs", 15).toString())
        showBitrate(bitrate)
        showGain(gain)

        startButton.setOnClickListener { startRecording() }
        stopButton.setOnClickListener { stopRecording() }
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

    private fun showBitrate(v: Float) {
        bitrateLabel.text = String.format(Locale.US, "Bitrate: %d Mbps (CBR)", v.toInt())
    }

    private fun showGain(v: Float) {
        gainLabel.text = String.format(Locale.US, "Gain: %.1f dB", v)
    }

    private fun readConfig(): RecorderConfig {
        val delay = (delayInput.text?.toString()?.trim()?.toIntOrNull() ?: 15).coerceIn(-500, 500)
        return RecorderConfig(
            width = resW[resIndex],
            height = resH[resIndex],
            fps = fpsOptions[fpsIndex],
            bitrateKbps = bitrateSlider.value.toInt() * 1000,
            gainDb = gainSlider.value,
            delayMs = delay,
            outputDir = RecorderConfig.DEFAULT_OUTPUT_DIR
        )
    }

    private fun savePrefs(c: RecorderConfig) {
        getSharedPreferences("hrecord", Context.MODE_PRIVATE).edit()
            .putInt("resIndex", resIndex)
            .putInt("fpsIndex", fpsIndex)
            .putFloat("bitrateMbps", c.bitrateKbps / 1000f)
            .putFloat("gainDb", c.gainDb)
            .putInt("delayMs", c.delayMs)
            .apply()
        delayInput.setText(c.delayMs.toString())
    }

    private fun startRecording() {
        val config = readConfig()
        savePrefs(config)
        val apkPath = applicationInfo.sourceDir
        busy = true
        startButton.isEnabled = false
        stopButton.isEnabled = false
        statusTitle.text = "Starting daemon…"
        io.execute {
            val error = if (!RootShell.isRootAvailable()) {
                "Root access was not granted. Allow H-Record in Magisk and try again."
            } else {
                DaemonController.start(apkPath, config)
            }
            ui.post {
                busy = false
                if (error != null) showError(error)
                refreshStatus()
            }
        }
    }

    private fun stopRecording() {
        busy = true
        startButton.isEnabled = false
        stopButton.isEnabled = false
        statusTitle.text = "Stopping, finalizing file…"
        io.execute {
            DaemonController.stop()
            ui.post {
                busy = false
                refreshStatus()
            }
        }
    }

    private fun refreshStatus() {
        if (busy || !polling.compareAndSet(false, true)) return
        io.execute {
            val result = DaemonController.queryStatus()
            ui.post {
                polling.set(false)
                if (!busy) render(result)
            }
        }
    }

    private fun render(result: RootShell.Result) {
        val lines = result.out.lines()
        when (lines.firstOrNull()) {
            "RUNNING" -> {
                statusTitle.text = "Daemon running"
                statusDetail.text = lines.drop(1).joinToString("\n").ifBlank { "Starting…" }
                startButton.isEnabled = false
                stopButton.isEnabled = true
            }
            "STOPPED" -> {
                statusTitle.text = "Daemon stopped"
                statusDetail.text = "Ready. Adjust settings and tap Start."
                startButton.isEnabled = true
                stopButton.isEnabled = false
            }
            else -> {
                statusTitle.text = "Root unavailable"
                statusDetail.text = result.out.ifBlank { "Grant root to H-Record in Magisk." }
                startButton.isEnabled = true
                stopButton.isEnabled = false
            }
        }
    }

    private fun showError(message: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("H-Record")
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }
}
