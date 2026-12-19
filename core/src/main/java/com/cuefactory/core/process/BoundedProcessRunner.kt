package com.cuefactory.core.process

import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Bounded diagnostics and a deadline covering both process exit and output EOF. */
object BoundedProcessRunner {
    data class Result(val exitCode: Int?, val output: String, val timedOut: Boolean, val cancelled: Boolean)
    private const val MAX_OUTPUT = 64 * 1024

    fun run(builder: ProcessBuilder, timeoutSeconds: Long, cancelled: () -> Boolean = { false }): Result {
        require(timeoutSeconds > 0) { "timeoutSeconds must be positive" }
        if (Thread.currentThread().isInterrupted || cancelled()) return Result(null, "", false, true)
        val started = System.nanoTime()
        val budget = TimeUnit.SECONDS.toNanos(timeoutSeconds)
        val process = builder.redirectErrorStream(true).start()
        val captured = ByteArrayOutputStream()
        val eof = CountDownLatch(1)
        val readError = AtomicReference<Exception?>(null)
        val reader = Thread({
            try {
                val buffer = ByteArray(8192)
                while (true) {
                    val count = process.inputStream.read(buffer)
                    if (count < 0) break
                    synchronized(captured) {
                        val keep = minOf(count, MAX_OUTPUT - captured.size())
                        if (keep > 0) captured.write(buffer, 0, keep)
                    }
                }
            } catch (e: Exception) {
                readError.set(e)
            } finally {
                eof.countDown()
            }
        }, "cuefactory-process-output").apply { isDaemon = true }
        var interrupted = false
        var timedOut = false
        var wasCancelled = false
        try {
            reader.start()
            // ffmpeg is always noninteractive; close stdin so a child cannot wait for input.
            process.outputStream.close()
            while (true) {
                if (Thread.currentThread().isInterrupted || cancelled()) {
                    wasCancelled = true
                    break
                }
                if (!process.isAlive && eof.count == 0L) break
                val remaining = budget - (System.nanoTime() - started)
                if (remaining <= 0L) {
                    timedOut = true
                    break
                }
                val slice = minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100))
                if (process.isAlive) process.waitFor(slice, TimeUnit.NANOSECONDS)
                else eof.await(slice, TimeUnit.NANOSECONDS)
            }
        } catch (_: InterruptedException) {
            interrupted = true
            wasCancelled = true
        } finally {
            // Clear interruption only during bounded cleanup, then restore it for the caller.
            interrupted = Thread.interrupted() || interrupted
            if (process.isAlive) {
                process.destroy()
                try {
                    if (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(800, TimeUnit.MILLISECONDS)
                    }
                } catch (_: InterruptedException) {
                    interrupted = true
                    process.destroyForcibly()
                }
            }
            // A shell descendant may retain a pipe after its parent exits. Closing that stream can
            // block on some JVMs; never allow cleanup/reader joining to defeat the caller's deadline.
            Thread({
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                runCatching { process.outputStream.close() }
            }, "cuefactory-process-close").apply { isDaemon = true; start() }
            if (interrupted) Thread.currentThread().interrupt()
        }
        val diagnostic = synchronized(captured) { captured.toByteArray().toString(Charsets.UTF_8).take(MAX_OUTPUT) }
        val error = readError.get()
        return Result(
            exitCode = if (process.isAlive || (error != null && !timedOut && !wasCancelled)) null else process.exitValue(),
            output = if (error == null) diagnostic else (diagnostic + "\noutput read failed: ${error.message}").take(MAX_OUTPUT),
            timedOut = timedOut,
            cancelled = wasCancelled,
        )
    }
}