package com.hikkiv.hrecorder

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.CompoundButton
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

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val polling = AtomicBoolean(false)
    private var busy = false
    private var resIndex = 0
    private var fpsIndex = 0
    private var orientIndex = 0

    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var resolutionInput: MaterialAutoCompleteTextView
    private lateinit var fpsInput: MaterialAutoCompleteTextView
    private lateinit var orientationInput: MaterialAutoCompleteTextView
    private lateinit var bitrateSlider: Slider
    private lateinit var bitrateLabel: TextView
    private lateinit var gainSlider: Slider
    private lateinit var gainLabel: TextView
    private lateinit var delayInput: TextInputEditText
    private lateinit var monitorSwitch: CompoundButton
    private lateinit var monitorSlider: Slider
    private lateinit var monitorLabel: TextView
    private lateinit var controlsSwitch: CompoundButton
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
        orientationInput = findViewById(R.id.orientationInput)
        bitrateSlider = findViewById(R.id.bitrateSlider)
        bitrateLabel = findViewById(R.id.bitrateLabel)
        gainSlider = findViewById(R.id.gainSlider)
        gainLabel = findViewById(R.id.gainLabel)
        delayInput = findViewById(R.id.delayInput)
        monitorSwitch = findViewById(R.id.monitorSwitch)
        monitorSlider = findViewById(R.id.monitorSlider)
        monitorLabel = findViewById(R.id.monitorLabel)
        controlsSwitch = findViewById(R.id.controlsSwitch)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)

        resolutionInput.setSimpleItems(Prefs.resLabels.toTypedArray())
        fpsInput.setSimpleItems(Prefs.fpsOptions.map { "$it fps" }.toTypedArray())
        orientationInput.setSimpleItems(Prefs.orientationLabels.toTypedArray())
        resolutionInput.setOnItemClickListener { _, _, p, _ -> resIndex = p }
        fpsInput.setOnItemClickListener { _, _, p, _ -> fpsIndex = p }
        orientationInput.setOnItemClickListener { _, _, p, _ -> orientIndex = p }
        bitrateSlider.addOnChangeListener { _, v, _ -> showBitrate(v) }
        gainSlider.addOnChangeListener { _, v, _ -> showGain(v) }
        monitorSlider.addOnChangeListener { _, v, _ -> showMonitor(v) }

        val prefs = Prefs.of(this)
        resIndex = prefs.getInt("resIndex", 0).coerceIn(0, Prefs.resLabels.size - 1)
        fpsIndex = prefs.getInt("fpsIndex", 0).coerceIn(0, Prefs.fpsOptions.size - 1)
        orientIndex = prefs.getInt("orientation", 0).coerceIn(0, Prefs.orientationLabels.size - 1)
        val bitrate = prefs.getFloat("bitrateMbps", 16f).coerceIn(2f, 40f)
        val gain = prefs.getFloat("gainDb", 0f).coerceIn(-30f, 6f)
        resolutionInput.setText(Prefs.resLabels[resIndex], false)
        fpsInput.setText("${Prefs.fpsOptions[fpsIndex]} fps", false)
        orientationInput.setText(Prefs.orientationLabels[orientIndex], false)
        bitrateSlider.value = bitrate
        gainSlider.value = gain
        delayInput.setText(prefs.getInt("delayMs", 15).toString())
        val monitorDb = prefs.getFloat("monitorDb", 0f).coerceIn(-30f, 0f)
        monitorSwitch.isChecked = prefs.getBoolean("monitor", true)
        monitorSlider.value = monitorDb
        showBitrate(bitrate)
        showGain(gain)
        showMonitor(monitorDb)

        controlsSwitch.isChecked = prefs.getBoolean("controls", true)
        controlsSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.of(this).edit().putBoolean("controls", on).apply()
            if (on) ControlService.start(this) else ControlService.stop(this)
        }
        if (controlsSwitch.isChecked) ControlService.start(this)
        askNotificationPermission()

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
        persist(readConfig())
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
    }

    private fun showBitrate(v: Float) {
        bitrateLabel.text = String.format(Locale.US, "Bitrate: %d Mbps (CBR)", v.toInt())
    }

    private fun showGain(v: Float) {
        gainLabel.text = String.format(Locale.US, "Gain: %.1f dB", v)
    }

    private fun showMonitor(v: Float) {
        monitorLabel.text = String.format(Locale.US, "Monitor volume: %.0f dB", v)
    }

    private fun readConfig(): RecorderConfig {
        val delay = (delayInput.text?.toString()?.trim()?.toIntOrNull() ?: 15).coerceIn(-2000, 2000)
        return RecorderConfig(
            width = Prefs.resW[resIndex],
            height = Prefs.resH[resIndex],
            fps = Prefs.fpsOptions[fpsIndex],
            bitrateKbps = bitrateSlider.value.toInt() * 1000,
            gainDb = gainSlider.value,
            delayMs = delay,
            outputDir = RecorderConfig.DEFAULT_OUTPUT_DIR,
            orientation = orientIndex,
            monitor = monitorSwitch.isChecked,
            monitorDb = monitorSlider.value
        )
    }

    /** Saves settings so the notification's Record button uses the same values. */
    private fun persist(c: RecorderConfig) {
        Prefs.of(this).edit()
            .putInt("resIndex", resIndex)
            .putInt("fpsIndex", fpsIndex)
            .putInt("orientation", orientIndex)
            .putFloat("bitrateMbps", c.bitrateKbps / 1000f)
            .putFloat("gainDb", c.gainDb)
            .putInt("delayMs", c.delayMs)
            .putBoolean("monitor", c.monitor)
            .putFloat("monitorDb", c.monitorDb)
            .apply()
    }

    private fun startRecording() {
        val config = readConfig()
        persist(config)
        delayInput.setText(config.delayMs.toString())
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
