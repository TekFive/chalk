package org.tekfive.chalk.classification.model

import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** The process is dead or can no longer be trusted, and has to be replaced. The message is fixed text. */
internal class WorkerFailure(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * One place in the pool. It starts a process when one is first needed and replaces a process that failed. Only
 * the thread that borrowed the slot uses it.
 */
internal class WorkerSlot(
    private val index: Int,
    private val launcher: WorkerLauncher,
    private val command: List<String>,
    private val workingDirectory: Path,
    private val manifestDigest: String,
    private val limits: ModelWorkerLimits,
    private val restarts: RestartBudget,
) {
    private var process: WorkerProcess? = null

    /**
     * Sends one request line and returns its checked answer.
     *
     * @throws ModelUnavailable if there is no valid answer. The process is then replaced on the next use, unless
     * it only declined the request.
     */
    fun exchange(line: ByteArray, requestId: String, units: List<ModelUnit>): ModelWorkerProtocol.Answer {
        try {
            val running = started()
            val answer = running.exchange(line, limits.requestDeadlineSeconds)
            return ModelWorkerProtocol.parseAnswer(answer, requestId, units)
        } catch (e: ModelWorkerProtocol.Rejected) {
            log.error("Model worker {} declined request {}: {}", index, requestId, e.message)
            throw ModelUnavailable("A model worker declined the request.", e)
        } catch (e: ModelWorkerProtocol.Violation) {
            discard(e)
            throw ModelUnavailable("A model worker gave an answer that is not valid.", e)
        } catch (e: WorkerFailure) {
            discard(e)
            throw ModelUnavailable("A model worker failed.", e)
        }
    }

    /** Asks the process to stop, and kills it if it does not. */
    fun close() {
        val running = process
            ?: return
        process = null
        running.close()
    }

    private fun started(): WorkerProcess {
        val running = process
        if (running != null && running.isAlive) {
            return running
        }
        if (running != null) {
            // It exited between requests, which is a failure nobody was waiting on.
            running.kill()
            process = null
            restarts.recordFailure()
        }
        if (!restarts.allowsStart()) {
            throw ModelUnavailable("Too many model worker processes failed. None is started for now.")
        }

        val launch = WorkerLaunch(command, workingDirectory, WorkerProcess.workerEnvironment())
        val created = WorkerProcess.start(index, launcher, launch, limits.maxResponseBytes)
        process = created
        val loaded = ModelWorkerProtocol.readyManifestDigest(created.awaitLine(limits.startupDeadlineSeconds, "start"))
        if (loaded != manifestDigest) {
            throw WorkerFailure("A model worker loaded a manifest other than the one the pool was created with.")
        }
        log.info("Model worker {} is ready (pid {}).", index, created.pid)
        return created
    }

    private fun discard(cause: Throwable) {
        log.error("Model worker {} failed and will be replaced.", index, cause)
        process?.kill()
        process = null
        restarts.recordFailure()
    }

    private companion object {
        val log = LoggerFactory.getLogger(WorkerSlot::class.java)
    }
}

/** One line a process wrote, or the reason there are no more. */
private sealed class Line {
    class Text(val value: String) : Line()

    object EndOfStream : Line()

    object Oversized : Line()
}

/** A running worker process, the thread that reads what it writes, and the thread that discards its errors. */
internal class WorkerProcess private constructor(
    private val index: Int,
    private val process: Process,
    private val maxResponseBytes: Int,
) {
    private val lines = LinkedBlockingQueue<Line>(OUTPUT_QUEUE_DEPTH)
    private val reader = thread(name = "ModelWorker[$index]-stdout", isDaemon = true) {
        readLines(process.inputStream)
    }

    init {
        // What a worker prints may repeat the text it was examining, so it is read and thrown away.
        thread(name = "ModelWorker[$index]-stderr", isDaemon = true) { discardAll(process.errorStream) }
    }

    val pid: Long
        get() = process.pid()

    val isAlive: Boolean
        get() = process.isAlive

    /** Writes one request line and returns the next line the process writes. Both share one deadline. */
    fun exchange(line: ByteArray, deadlineSeconds: Long): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(deadlineSeconds)
        write(line, deadlineSeconds)
        return awaitLine(maxOf(0L, deadline - System.nanoTime()), "answer", TimeUnit.NANOSECONDS)
    }

    /** @throws WorkerFailure if no line arrives in time, or the process stopped writing. */
    fun awaitLine(timeout: Long, action: String, unit: TimeUnit = TimeUnit.SECONDS): String {
        val line = try {
            lines.poll(timeout, unit)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw WorkerFailure("Interrupted while waiting for a model worker to $action.")
        }
        return when (line) {
            null -> throw WorkerFailure("A model worker did not $action in time.")
            is Line.EndOfStream -> throw ended(action)
            is Line.Oversized -> throw WorkerFailure("A model worker's answer was larger than allowed.")
            is Line.Text -> line.value
        }
    }

    fun close() {
        try {
            write(PythonModelWorkers.encodeLine(ModelWorkerProtocol.closeMessage()), CLOSE_WAIT_SECONDS)
            process.waitFor(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: WorkerFailure) {
            log.debug("Model worker {} did not take the close message.", index)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            kill()
        }
    }

    fun kill() {
        reader.interrupt()
        if (process.isAlive) {
            process.destroyForcibly()
        }
    }

    private fun write(line: ByteArray, deadlineSeconds: Long) {
        val written = CompletableFuture<Unit>()
        // A write blocks when the process stops reading. It runs on its own thread so that it can be given up
        // on; killing the process then releases it.
        Thread.ofVirtual().name("ModelWorker[$index]-stdin").start {
            try {
                val stdin = process.outputStream
                stdin.write(line)
                stdin.write(NEWLINE)
                stdin.flush()
                written.complete(Unit)
            } catch (e: IOException) {
                written.completeExceptionally(e)
            }
        }
        try {
            written.get(deadlineSeconds, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            throw WorkerFailure("A model worker did not take the request in time.")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw WorkerFailure("Interrupted while writing to a model worker.")
        } catch (_: ExecutionException) {
            throw WorkerFailure("A request could not be written to a model worker.")
        }
    }

    private fun ended(action: String): WorkerFailure {
        // The output can close a moment before the process is gone, so the exit code is waited for briefly.
        val hasExited = try {
            process.waitFor(EXIT_WAIT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (hasExited) {
            return WorkerFailure("A model worker exited with code ${process.exitValue()} before it could $action.")
        }
        return WorkerFailure("A model worker stopped writing before it could $action.")
    }

    /** Splits what the process writes into lines, and gives up on a line longer than the limit. */
    private fun readLines(stream: InputStream) {
        val buffer = ByteArrayOutputStream()
        try {
            stream.buffered().use { input ->
                var byte = input.read()
                while (byte >= 0) {
                    if (byte == NEWLINE_BYTE) {
                        lines.put(Line.Text(buffer.toString(StandardCharsets.UTF_8)))
                        buffer.reset()
                    } else {
                        buffer.write(byte)
                    }
                    if (buffer.size() > maxResponseBytes) {
                        lines.put(Line.Oversized)
                        return
                    }
                    byte = input.read()
                }
            }
            lines.put(Line.EndOfStream)
        } catch (e: IOException) {
            log.debug("The output of model worker {} ended with an error.", index, e)
            lines.offer(Line.EndOfStream)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun discardAll(stream: InputStream) {
        var discarded = 0L
        try {
            stream.use { input ->
                val buffer = ByteArray(DISCARD_BUFFER_BYTES)
                var count = input.read(buffer)
                while (count >= 0) {
                    discarded += count
                    count = input.read(buffer)
                }
            }
        } catch (e: IOException) {
            log.debug("The error output of model worker {} ended with an error.", index, e)
        }
        log.debug("Model worker {} printed {} bytes, which were discarded.", index, discarded)
    }

    companion object {
        private val log = LoggerFactory.getLogger(WorkerProcess::class.java)

        private const val OUTPUT_QUEUE_DEPTH = 2
        private const val DISCARD_BUFFER_BYTES = 8_192
        private const val CLOSE_WAIT_SECONDS = 2L
        private const val EXIT_WAIT_MILLIS = 100L
        private const val NEWLINE_BYTE = '\n'.code
        private val NEWLINE = byteArrayOf(NEWLINE_BYTE.toByte())

        // The application's environment can hold database passwords and keys. The worker runs large third-party
        // libraries and needs none of them, so it is given only what Python and those libraries read.
        private val PASSED_ON = setOf(
            "PATH", "HOME", "LANG", "LC_ALL", "TMPDIR", "LD_LIBRARY_PATH", "VIRTUAL_ENV",
            "HF_HOME", "HF_HUB_CACHE", "TORCH_HOME", "XDG_CACHE_HOME",
        )
        private val PASSED_ON_PREFIXES = listOf("CUDA_", "NVIDIA_", "OMP_", "MKL_", "PYTORCH_")

        /** The part of the application's environment a worker may have, with downloads turned off. */
        fun workerEnvironment(): Map<String, String> {
            val environment = LinkedHashMap<String, String>()
            for ((name, value) in System.getenv()) {
                if (name in PASSED_ON || PASSED_ON_PREFIXES.any { name.startsWith(it) }) {
                    environment[name] = value
                }
            }
            // Models are installed ahead of time. A worker never fetches one while it runs.
            environment["HF_HUB_OFFLINE"] = "1"
            environment["TRANSFORMERS_OFFLINE"] = "1"
            environment["PYTHONUTF8"] = "1"
            return environment
        }

        /** @throws WorkerFailure if the process cannot be started. */
        fun start(index: Int, launcher: WorkerLauncher, launch: WorkerLaunch, maxResponseBytes: Int): WorkerProcess {
            val process = try {
                launcher.start(launch)
            } catch (e: IOException) {
                throw WorkerFailure("A model worker process could not be started.", e)
            }
            log.info("Started model worker {} (pid {}).", index, process.pid())
            return WorkerProcess(index, process, maxResponseBytes)
        }
    }
}
