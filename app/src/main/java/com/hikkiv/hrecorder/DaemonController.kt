package com.hikkiv.hrecorder

object DaemonController {

    const val DIR = "/data/local/tmp/hrecord"
    const val DAEMON_CLASS = "com.hikkiv.hrecorder.RecorderDaemon"

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** Returns null on success, or an error message. */
    fun start(apkPath: String, config: RecorderConfig): String? {
        val args = config.toArgs().joinToString(" ") { shQuote(it) }
        val script = StringBuilder()
            .append("mkdir -p $DIR; ")
            .append("if [ -f $DIR/daemon.pid ] && kill -0 \$(cat $DIR/daemon.pid) 2>/dev/null; then echo ALREADY; exit 0; fi; ")
            .append("rm -f $DIR/daemon.pid $DIR/daemon.log $DIR/daemon.out $DIR/status $DIR/stop; ")
            .append("CLASSPATH=${shQuote(apkPath)} nohup app_process /system/bin ")
            .append("--nice-name=hrecord_daemon $DAEMON_CLASS $args ")
            .append("> $DIR/daemon.out 2>&1 < /dev/null & ")
            .append("sleep 3; ")
            .append("P=\$(cat $DIR/daemon.pid 2>/dev/null); ")
            .append("if [ -n \"\$P\" ] && kill -0 \$P 2>/dev/null; then echo STARTED; ")
            .append("else echo FAILED; tail -n 12 $DIR/daemon.log 2>/dev/null; tail -n 8 $DIR/daemon.out 2>/dev/null; fi")
            .toString()

        val result = RootShell.run(script, 20_000)
        val lines = result.out.lines()
        return when (lines.firstOrNull()) {
            "STARTED", "ALREADY" -> null
            "FAILED" -> "Daemon failed to start.\n\n" + lines.drop(1).joinToString("\n")
            else -> "Could not run su: ${result.out}"
        }
    }

    /** Asks the daemon to finalize the file via a stop flag; kills it only as a last resort. */
    fun stop() {
        val script = "touch $DIR/stop; " +
            "P=\$(cat $DIR/daemon.pid 2>/dev/null); " +
            "if [ -n \"\$P\" ]; then " +
            "for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do " +
            "kill -0 \$P 2>/dev/null || break; sleep 0.5; done; " +
            "if kill -0 \$P 2>/dev/null; then kill -TERM \$P 2>/dev/null; sleep 1; " +
            "kill -0 \$P 2>/dev/null && kill -9 \$P 2>/dev/null; fi; fi; " +
            "rm -f $DIR/daemon.pid $DIR/stop; echo done"
        RootShell.run(script, 25_000)
    }

    /** Output: first line RUNNING or STOPPED; following lines are the daemon's status text. */
    fun queryStatus(): RootShell.Result {
        val script = "if [ -f $DIR/daemon.pid ] && kill -0 \$(cat $DIR/daemon.pid) 2>/dev/null; " +
            "then echo RUNNING; cat $DIR/status 2>/dev/null; else echo STOPPED; fi"
        return RootShell.run(script, 8_000)
    }
}
