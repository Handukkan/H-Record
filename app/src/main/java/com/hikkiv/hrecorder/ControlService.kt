package com.hikkiv.hrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that owns the Record / Stop notification. The recorder itself
 * is the root daemon; this service only starts it, stops it and shows its state.
 */
class ControlService : Service() {

    private enum class State { IDLE, STARTING, RECORDING, STOPPING, NO_ROOT }

    private lateinit var worker: HandlerThread
    private lateinit var handler: Handler
    private lateinit var nm: NotificationManager

    @Volatile private var state = State.IDLE
    @Volatile private var message = ""
    @Volatile private var sinceMs = 0L
    @Volatile private var quitting = false
    private var shownKey = ""

    private val pollTask = object : Runnable {
        override fun run() {
            poll()
            // Every poll spawns a root shell; while recording (usually in a game) poll rarely.
            handler.postDelayed(this, if (state == State.RECORDING) 15_000L else 3_000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID, "Recorder controls", NotificationManager.IMPORTANCE_LOW
        )
        channel.setShowBadge(false)
        nm.createNotificationChannel(channel)

        worker = HandlerThread("hrec-control").also { it.start() }
        handler = Handler(worker.looper)

        goForeground(build())
        shownKey = key()
        handler.post(pollTask)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RECORD -> handler.post { doRecord() }
            ACTION_STOP -> handler.post { doStop() }
            ACTION_QUIT -> {
                quitting = true
                handler.removeCallbacksAndMessages(null)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        quitting = true
        handler.removeCallbacksAndMessages(null)
        worker.quitSafely()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- actions

    private fun doRecord() {
        if (quitting) return
        if (state == State.RECORDING || state == State.STARTING) return
        setState(State.STARTING, "")
        val cfg = Prefs.loadConfig(this)
        val error = if (!RootShell.isRootAvailable()) {
            "Root access not granted"
        } else {
            DaemonController.start(applicationInfo.sourceDir, cfg)
        }
        if (error != null) {
            setState(State.IDLE, error.lines().firstOrNull { it.isNotBlank() } ?: "Start failed")
        } else {
            poll()
        }
    }

    private fun doStop() {
        if (quitting) return
        if (state != State.RECORDING) {
            poll()
            return
        }
        setState(State.STOPPING)
        DaemonController.stop()
        setState(State.IDLE, "Saved to Movies/H-Record")
        poll()
    }

    private fun poll() {
        if (quitting) return
        val r = DaemonController.queryStatus()
        when (r.out.lines().firstOrNull()) {
            "RUNNING" -> {
                if (state != State.RECORDING) {
                    val m = Regex("Recording (\\d+):(\\d+)").find(r.out)
                    val secs = if (m != null) {
                        m.groupValues[1].toLong() * 60 + m.groupValues[2].toLong()
                    } else 0L
                    sinceMs = System.currentTimeMillis() - secs * 1000
                }
                setState(State.RECORDING, "")
            }
            "STOPPED" -> when (state) {
                State.IDLE -> {}
                State.NO_ROOT -> setState(State.IDLE, "")
                State.RECORDING -> setState(State.IDLE, "Recording ended")
                else -> setState(State.IDLE)
            }
            else -> if (state != State.NO_ROOT) {
                setState(State.NO_ROOT, "Root not available. Grant H-Record in Magisk.")
            }
        }
    }

    // ----------------------------------------------------------- notification

    private fun key(): String = state.name + "|" + message

    private fun setState(s: State, msg: String? = null) {
        if (quitting) return
        state = s
        if (msg != null) message = msg
        val k = key()
        if (k != shownKey) {
            shownKey = k
            nm.notify(NOTIF_ID, build())
        }
    }

    private fun goForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun action(name: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code,
            Intent(this, ControlService::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun build(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_record)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        when (state) {
            State.IDLE -> {
                b.setContentTitle("H-Record ready")
                b.setContentText(message.ifBlank { "Tap Record to start capturing" })
                b.addAction(0, "Record", action(ACTION_RECORD, 1))
                b.addAction(0, "Close", action(ACTION_QUIT, 3))
            }
            State.STARTING -> {
                b.setContentTitle("Starting…")
                b.setContentText("Launching the root recorder")
            }
            State.RECORDING -> {
                b.setContentTitle("Recording")
                b.setContentText("Tap Stop to save the file")
                b.setShowWhen(true)
                b.setUsesChronometer(true)
                b.setWhen(sinceMs)
                b.addAction(0, "Stop", action(ACTION_STOP, 2))
            }
            State.STOPPING -> {
                b.setContentTitle("Saving…")
                b.setContentText("Finalizing the file")
            }
            State.NO_ROOT -> {
                b.setContentTitle("Root unavailable")
                b.setContentText(message)
                b.addAction(0, "Retry", action(ACTION_RECORD, 1))
                b.addAction(0, "Close", action(ACTION_QUIT, 3))
            }
        }
        return b.build()
    }

    companion object {
        const val ACTION_RECORD = "com.hikkiv.hrecorder.RECORD"
        const val ACTION_STOP = "com.hikkiv.hrecorder.STOP"
        const val ACTION_QUIT = "com.hikkiv.hrecorder.QUIT"
        private const val CHANNEL_ID = "hrecord_controls"
        private const val NOTIF_ID = 1

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, ControlService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ControlService::class.java))
        }
    }
}
