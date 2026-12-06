package com.hikkiv.hrecorder

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.CompoundButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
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
    private var encIndex = 0
    private var codecIndex = 0
    private var modeIndex = 0

    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var resolutionInput: MaterialAutoCompleteTextView
    private lateinit var fpsInput: MaterialAutoCompleteTextView
    private lateinit var orientationInput: MaterialAutoCompleteTextView
    private lateinit var encoderInput: MaterialAutoCompleteTextView
    private lateinit var codecInput: MaterialAutoCompleteTextView
    private lateinit var modeInput: MaterialAutoCompleteTextView
    private lateinit var keyframeInput: TextInputEditText
    private lateinit var bframesSwitch: CompoundButton
    private lateinit var encoderCustomBox: View
    private lateinit var customResBox: View
    private lateinit var customWidth: TextInputEditText
    private lateinit var customHeight: TextInputEditText
    private lateinit var customResNote: TextView
    private lateinit var customFpsLayout: View
    private lateinit var customFpsInput: TextInputEditText
    private lateinit var bitrateSlider: Slider
    private lateinit var bitrateLabel: TextView
    private lateinit var gainSlider: Slider
    private lateinit var gainLabel: TextView
    private lateinit var delayInput: TextInputEditText
    private lateinit var monitorSwitch: CompoundButton
    private lateinit var monitorSlider: Slider
    private lateinit var monitorLabel: TextView
    private lateinit var fragmentSwitch: CompoundButton
    private lateinit var audioSwitch: CompoundButton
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
        encoderInput = findViewById(R.id.encoderInput)
        codecInput = findViewById(R.id.codecInput)
        modeInput = findViewById(R.id.modeInput)
        keyframeInput = findViewById(R.id.keyframeInput)
        bframesSwitch = findViewById(R.id.bframesSwitch)
        encoderCustomBox = findViewById(R.id.encoderCustomBox)
        customResBox = findViewById(R.id.customResBox)
        customWidth = findViewById(R.id.customWidth)
        customHeight = findViewById(R.id.customHeight)
        customResNote = findViewById(R.id.customResNote)
        customFpsLayout = findViewById(R.id.customFpsLayout)
        customFpsInput = findViewById(R.id.customFpsInput)
        bitrateSlider = findViewById(R.id.bitrateSlider)
        bitrateLabel = findViewById(R.id.bitrateLabel)
        gainSlider = findViewById(R.id.gainSlider)
        gainLabel = findViewById(R.id.gainLabel)
        delayInput = findViewById(R.id.delayInput)
        monitorSwitch = findViewById(R.id.monitorSwitch)
        monitorSlider = findViewById(R.id.monitorSlider)
        monitorLabel = findViewById(R.id.monitorLabel)
        fragmentSwitch = findViewById(R.id.fragmentSwitch)
        audioSwitch = findViewById(R.id.audioSwitch)
        controlsSwitch = findViewById(R.id.controlsSwitch)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)

        resolutionInput.setSimpleItems(Prefs.resLabels.toTypedArray())
        fpsInput.setSimpleItems(Prefs.fpsLabels.toTypedArray())
        orientationInput.setSimpleItems(Prefs.orientationLabels.toTypedArray())
        encoderInput.setSimpleItems(Prefs.encLabels.toTypedArray())
        codecInput.setSimpleItems(Prefs.codecLabels.toTypedArray())
        modeInput.setSimpleItems(Prefs.modeLabels.toTypedArray())
        resolutionInput.setOnItemClickListener { _, _, p, _ ->
            resIndex = p
            updateCustomViews()
        }
        fpsInput.setOnItemClickListener { _, _, p, _ ->
            fpsIndex = p
            updateCustomViews()
        }
        encoderInput.setOnItemClickListener { _, _, p, _ ->
            encIndex = p
            updateCustomViews()
        }
        orientationInput.setOnItemClickListener { _, _, p, _ -> orientIndex = p }
        codecInput.setOnItemClickListener { _, _, p, _ -> codecIndex = p }
        modeInput.setOnItemClickListener { _, _, p, _ -> modeIndex = p }
        bitrateSlider.addOnChangeListener { _, v, _ -> showBitrate(v) }
        gainSlider.addOnChangeListener { _, v, _ -> showGain(v) }
        monitorSlider.addOnChangeListener { _, v, _ -> showMonitor(v) }
        customWidth.doAfterTextChanged { updateResNote() }
        customHeight.doAfterTextChanged { updateResNote() }

        val prefs = Prefs.of(this)
        resIndex = prefs.getInt("resIndex", 0).coerceIn(0, Prefs.resLabels.size - 1)
        fpsIndex = prefs.getInt("fpsIndex", 0).coerceIn(0, Prefs.fpsLabels.size - 1)
        orientIndex = prefs.getInt("orientation", 0).coerceIn(0, Prefs.orientationLabels.size - 1)
        encIndex = prefs.getInt("encIndex", 0).coerceIn(0, Prefs.encLabels.size - 1)
        codecIndex = prefs.getInt("codec", 0).coerceIn(0, Prefs.codecLabels.size - 1)
        modeIndex = prefs.getInt("bmode", 0).coerceIn(0, Prefs.modeLabels.size - 1)
        val bitrate = prefs.getFloat("bitrateMbps", 16f).coerceIn(Prefs.MIN_MBPS, 40f)
        val gain = prefs.getFloat("gainDb", 0f).coerceIn(-30f, 6f)
        resolutionInput.setText(Prefs.resLabels[resIndex], false)
        fpsInput.setText(Prefs.fpsLabels[fpsIndex], false)
        orientationInput.setText(Prefs.orientationLabels[orientIndex], false)
        encoderInput.setText(Prefs.encLabels[encIndex], false)
        codecInput.setText(Prefs.codecLabels[codecIndex], false)
        modeInput.setText(Prefs.modeLabels[modeIndex], false)
        keyframeInput.setText(prefs.getInt("keySec", 1).coerceIn(1, 30).toString())
        bframesSwitch.isChecked = prefs.getBoolean("bframes", false)
        customWidth.setText(prefs.getInt("customW", Prefs.DEFAULT_CUSTOM_W).toString())
        customHeight.setText(prefs.getInt("customH", Prefs.DEFAULT_CUSTOM_H).toString())
        customFpsInput.setText(prefs.getInt("customFps", Prefs.DEFAULT_CUSTOM_FPS).toString())
        bitrateSlider.value = bitrate
        gainSlider.value = gain
        delayInput.setText(prefs.getInt("delayMs", 15).toString())
        val monitorDb = prefs.getFloat("monitorDb", 0f).coerceIn(-30f, 0f)
        monitorSwitch.isChecked = prefs.getBoolean("monitor", true)
        monitorSlider.value = monitorDb
        fragmentSwitch.isChecked = prefs.getBoolean("fragment", false)
        audioSwitch.isChecked = prefs.getBoolean("audio", true)
        showBitrate(bitrate)
        showGain(gain)
        showMonitor(monitorDb)
        updateCustomViews()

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
        bitrateLabel.text = String.format(Locale.US, "Bitrate: %.1f Mbps", v)
    }

    private fun showGain(v: Float) {
        gainLabel.text = String.format(Locale.US, "Gain: %.1f dB", v)
    }

    private fun showMonitor(v: Float) {
        monitorLabel.text = String.format(Locale.US, "Monitor volume: %.0f dB", v)
    }

    // ------------------------------------------------- custom res / fps / encoder

    private fun updateCustomViews() {
        customResBox.visibility = if (resIndex == Prefs.RES_CUSTOM) View.VISIBLE else View.GONE
        customFpsLayout.visibility = if (fpsIndex == Prefs.FPS_CUSTOM) View.VISIBLE else View.GONE
        encoderCustomBox.visibility = if (encIndex == Prefs.ENC_CUSTOM) View.VISIBLE else View.GONE
        updateResNote()
    }

    private fun updateResNote() {
        val w = customWidth.text?.toString()?.trim()?.toIntOrNull()
        val h = customHeight.text?.toString()?.trim()?.toIntOrNull()
        customResNote.text = if (w == null || h == null) {
            "Enter width and height"
        } else {
            "Records ${Prefs.alignSize(w)} x ${Prefs.alignSize(h)} (rounded to a multiple of 16, long side follows Rotation)"
        }
    }

    private fun customW(): Int = Prefs.alignSize(
        customWidth.text?.toString()?.trim()?.toIntOrNull() ?: Prefs.DEFAULT_CUSTOM_W
    )

    private fun customH(): Int = Prefs.alignSize(
        customHeight.text?.toString()?.trim()?.toIntOrNull() ?: Prefs.DEFAULT_CUSTOM_H
    )

    private fun customFps(): Int = Prefs.clampFps(
        customFpsInput.text?.toString()?.trim()?.toIntOrNull() ?: Prefs.DEFAULT_CUSTOM_FPS
    )

    private fun keySec(): Int =
        (keyframeInput.text?.toString()?.trim()?.toIntOrNull() ?: 1).coerceIn(1, 30)

    // ----------------------------------------------------------------- config

    private fun readConfig(): RecorderConfig {
        val delay = (delayInput.text?.toString()?.trim()?.toIntOrNull() ?: 15).coerceIn(-2000, 2000)
        val customRes = resIndex == Prefs.RES_CUSTOM
        val customRate = fpsIndex == Prefs.FPS_CUSTOM
        val enc = Prefs.resolveEnc(encIndex, codecIndex, modeIndex, keySec(), bframesSwitch.isChecked)
        return RecorderConfig(
            width = if (customRes) customW() else Prefs.resW[resIndex],
            height = if (customRes) customH() else Prefs.resH[resIndex],
            fps = if (customRate) customFps() else Prefs.fpsValues[fpsIndex],
            bitrateKbps = (bitrateSlider.value * 1000f).toInt(),
            gainDb = gainSlider.value,
            delayMs = delay,
            outputDir = RecorderConfig.DEFAULT_OUTPUT_DIR,
            orientation = orientIndex,
            monitor = monitorSwitch.isChecked,
            monitorDb = monitorSlider.value,
            codec = enc.codec,
            bitrateMode = enc.mode,
            keyframeSec = enc.keySec,
            bframes = enc.bframes,
            fragment = fragmentSwitch.isChecked,
            audio = audioSwitch.isChecked
        )
    }

    /** Saves settings so the notification's Record button uses the same values. */
    private fun persist(c: RecorderConfig) {
        Prefs.of(this).edit()
            .putInt("resIndex", resIndex)
            .putInt("fpsIndex", fpsIndex)
            .putInt("customW", customW())
            .putInt("customH", customH())
            .putInt("customFps", customFps())
            .putInt("orientation", orientIndex)
            .putInt("encIndex", encIndex)
            .putInt("codec", codecIndex)
            .putInt("bmode", modeIndex)
            .putInt("keySec", keySec())
            .putBoolean("bframes", bframesSwitch.isChecked)
            .putBoolean("fragment", c.fragment)
            .putBoolean("audio", c.audio)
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
        customWidth.setText(customW().toString())
        customHeight.setText(customH().toString())
        customFpsInput.setText(customFps().toString())
        keyframeInput.setText(keySec().toString())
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
