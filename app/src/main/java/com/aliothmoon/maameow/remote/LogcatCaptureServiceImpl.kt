package com.aliothmoon.maameow.remote

import android.os.ParcelFileDescriptor
import com.aliothmoon.maameow.ILogcatService
import com.aliothmoon.maameow.remote.internal.LogcatNoiseFilter
import com.aliothmoon.maameow.root.ProcessExit
import com.aliothmoon.maameow.third.Ln
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap

class LogcatCaptureServiceImpl : ILogcatService.Stub() {

    companion object {
        private const val TAG = "LogcatCapture"
    }

    private val watchTargets = ConcurrentHashMap<Int, Process>()

    init {
        Thread {
            while (true) {
                Thread.sleep(5000)
                watchTargets.forEach { (pid, process) ->
                    if (!File("/proc/$pid").exists()) {
                        Ln.i("$TAG: PID $pid gone, stopping its logcat")
                        process.destroyForcibly()
                        watchTargets.remove(pid, process)
                    }
                }
            }
        }.apply { name = "logcat-watchdog"; isDaemon = true }.start()
    }

    override fun destroy() {
        // logcat --pid 盯着的进程死后不再有输出，等不来 SIGPIPE，不收就成了孤儿
        ProcessExit.exit("destroy requested") { watchTargets.values.forEach { it.destroyForcibly() } }
    }

    override fun startCaptureToPipe(pid: Int, outPipe: ParcelFileDescriptor?) {
        if (outPipe == null || pid <= 0) {
            runCatching { outPipe?.close() }
            return
        }
        if (watchTargets.containsKey(pid)) {
            runCatching { outPipe.close() }
            return
        }
        Ln.i("$TAG: Capturing PID $pid -> pipe")
        val process = try {
            ProcessBuilder("logcat", "-T", "10", "--pid=$pid")
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            Ln.e("$TAG: start logcat pid=$pid failed: ${e.message}")
            runCatching { outPipe.close() }
            return
        }
        if (watchTargets.putIfAbsent(pid, process) != null) {
            process.destroyForcibly()
            runCatching { outPipe.close() }
            return
        }

        Thread {
            try {
                val filter = LogcatNoiseFilter()
                ParcelFileDescriptor.AutoCloseOutputStream(outPipe).use { rawOut ->
                    BufferedWriter(OutputStreamWriter(rawOut, Charsets.UTF_8)).use { writer ->
                        process.inputStream.bufferedReader().use { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (filter.accept(line)) {
                                    writer.write(line)
                                    writer.newLine()
                                }
                                if (!reader.ready()) writer.flush()
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Ln.w("$TAG: pipe stream for pid=$pid ended: ${e.message}")
            } finally {
                process.destroyForcibly()
                watchTargets.remove(pid, process)
            }
        }.apply { name = "logcat-pipe-$pid"; isDaemon = true }.start()
    }
}
