package org.tekfive.chalk.classification.model

import org.slf4j.LoggerFactory
import org.tekfive.ack.Ack
import org.tekfive.jfk.JsonObject
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Runs language models in a pool of Python worker processes. Each process keeps the models it has loaded, and
 * serves one request at a time, so the number of processes is the number of requests that run at once.
 *
 * A caller borrows a free process, or waits a bounded time for one. A process that times out, exits, or answers
 * with anything but a valid message is killed and replaced on its next use. Replacements are limited, so a worker
 * that cannot run is not restarted without end.
 *
 * The lines exchanged hold the text being examined. They are never logged, and neither is anything a worker
 * prints.
 */
class PythonModelWorkers internal constructor(
    private val command: List<String>,
    private val workingDirectory: Path,
    override val manifestDigest: String,
    private val limits: ModelWorkerLimits,
    private val launcher: WorkerLauncher = DirectWorkerLauncher,
) : ModelProvider(),
    AutoCloseable {
    private val idle = ArrayBlockingQueue<WorkerSlot>(limits.workerCount)
    private val lock = Any()
    private var isClosed = false

    init {
        val restarts = RestartBudget(limits.restartBudget, TimeUnit.SECONDS.toMillis(limits.restartWindowSeconds))
        for (index in 0..<limits.workerCount) {
            idle.add(WorkerSlot(index, launcher, command, workingDirectory, manifestDigest, limits, restarts))
        }
    }

    /**
     * Reads the settings and the manifest. No process is started until the first request. [launcher] starts each
     * process. The default runs it as a plain child of the application.
     *
     * @throws ModelUnavailable if the worker's files are missing.
     */
    constructor(launcher: WorkerLauncher = DirectWorkerLauncher) : this(
        command = listOf(
            pythonExecutable(),
            existing(ModelWorkerFiles.script()).toString(),
            "--manifest",
            existing(ModelWorkerFiles.manifest()).toString(),
        ),
        workingDirectory = ModelWorkerFiles.root(),
        manifestDigest = ModelWorkerFiles.manifestDigest(),
        limits = configuredLimits(),
        launcher = launcher,
    )

    override fun analyze(request: ModelRequest): ModelAnalysis {
        val batches = Batches(request, limits)
        val slot = borrow()
        try {
            val matches = mutableListOf<ModelMatch>()
            val failed = HashSet<Int>(batches.oversizedUnitIds)
            for (batch in batches.batches) {
                val requestId = UUID.randomUUID().toString()
                val line = encodeLine(ModelWorkerProtocol.request(requestId, request, batch))
                val answer = slot.exchange(line, requestId, batch)
                matches += answer.matches
                for ((unitId, error) in answer.failedUnits) {
                    log.error("Model {} failed on a unit of request {}: {}", request.modelKey, requestId, error)
                    failed += unitId
                }
            }
            return ModelAnalysis(matches, failed)
        } finally {
            giveBack(slot)
        }
    }

    /** Stops every worker process. A request in flight fails. Later requests are refused. */
    override fun close() {
        val free = mutableListOf<WorkerSlot>()
        synchronized(lock) {
            if (isClosed) {
                return
            }
            isClosed = true
            idle.drainTo(free)
        }
        for (slot in free) {
            slot.close()
        }
    }

    private fun borrow(): WorkerSlot {
        synchronized(lock) {
            if (isClosed) {
                throw ModelUnavailable("The model workers are shut down.")
            }
        }
        val slot = try {
            idle.poll(limits.workerWaitSeconds, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ModelUnavailable("Interrupted while waiting for a free model worker.")
        }
        return slot
            ?: throw ModelUnavailable("No model worker became free in time.")
    }

    private fun giveBack(slot: WorkerSlot) {
        // Closing and returning take the same lock, so a process is never returned to a pool nobody will empty.
        val isLate = synchronized(lock) {
            if (!isClosed) {
                idle.add(slot)
            }
            isClosed
        }
        if (isLate) {
            slot.close()
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(PythonModelWorkers::class.java)

        private const val MAX_WORKERS = 8
        private const val MEBIBYTE = 1024 * 1024

        private val pythonExecutable = Ack.string(
            "CLASSIFICATION_MODEL_PYTHON_EXECUTABLE",
            description = "The Python interpreter that runs the model worker. It needs the worker's packages " +
                "installed.",
        ) { ModelWorkerFiles.root().resolve(".venv/bin/python").toString() }

        private val workerCount = Ack.int(
            "CLASSIFICATION_MODEL_WORKER_COUNT",
            1,
            min = 1,
            max = MAX_WORKERS,
            description = "Model worker processes. Each serves one request at a time and holds its own copy of " +
                "every model it has loaded.",
        )

        private val workerWaitSeconds = Ack.long(
            "CLASSIFICATION_MODEL_WORKER_WAIT_SECONDS",
            30L,
            min = 1L,
            description = "Seconds a request waits for a free model worker before it fails.",
        )

        private val startupDeadlineSeconds = Ack.long(
            "CLASSIFICATION_MODEL_STARTUP_DEADLINE_SECONDS",
            60L,
            min = 1L,
            description = "Seconds a model worker process may take to report ready.",
        )

        private val requestDeadlineSeconds = Ack.long(
            "CLASSIFICATION_MODEL_REQUEST_DEADLINE_SECONDS",
            300L,
            min = 1L,
            description = "Seconds one model request may take, including loading the model on its first use.",
        )

        private val restartBudget = Ack.int(
            "CLASSIFICATION_MODEL_RESTART_BUDGET",
            3,
            min = 0,
            description = "Failed model worker processes that are replaced within the restart window.",
        )

        private val restartWindowSeconds = Ack.long(
            "CLASSIFICATION_MODEL_RESTART_WINDOW_SECONDS",
            600L,
            min = 1L,
            description = "Seconds over which failed model worker processes are counted.",
        )

        private val maxUnitsPerRequest = Ack.int(
            "CLASSIFICATION_MODEL_MAX_UNITS_PER_REQUEST",
            500,
            min = 1,
            description = "Most values sent to a model worker in one request. More are sent as further requests.",
        )

        private val maxRequestBytes = Ack.int(
            "CLASSIFICATION_MODEL_MAX_REQUEST_BYTES",
            4 * MEBIBYTE,
            min = 1,
            description = "Largest request, in bytes, sent to a model worker. A single value that does not fit " +
                "is not examined.",
        )

        private val maxResponseBytes = Ack.int(
            "CLASSIFICATION_MODEL_MAX_RESPONSE_BYTES",
            16 * MEBIBYTE,
            min = 1,
            description = "Largest answer, in bytes, accepted from a model worker.",
        )

        private fun configuredLimits(): ModelWorkerLimits {
            return ModelWorkerLimits(
                workerCount = workerCount(),
                workerWaitSeconds = workerWaitSeconds(),
                startupDeadlineSeconds = startupDeadlineSeconds(),
                requestDeadlineSeconds = requestDeadlineSeconds(),
                restartBudget = restartBudget(),
                restartWindowSeconds = restartWindowSeconds(),
                maxUnitsPerRequest = maxUnitsPerRequest(),
                maxRequestBytes = maxRequestBytes(),
                maxResponseBytes = maxResponseBytes(),
            )
        }

        private fun existing(file: Path): Path {
            if (!Files.isRegularFile(file)) {
                throw ModelUnavailable("A model worker file is missing at $file.")
            }
            return file
        }

        /** One message as one line. A line break inside a text is already escaped, so only formatting is removed. */
        internal fun encodeLine(message: JsonObject): ByteArray {
            return message.toJsonString().replace("\r", "").replace("\n", "").toByteArray(StandardCharsets.UTF_8)
        }
    }
}

/** The pool's settings as they were when the pool was created. */
internal class ModelWorkerLimits(
    val workerCount: Int,
    val workerWaitSeconds: Long,
    val startupDeadlineSeconds: Long,
    val requestDeadlineSeconds: Long,
    val restartBudget: Int,
    val restartWindowSeconds: Long,
    val maxUnitsPerRequest: Int,
    val maxRequestBytes: Int,
    val maxResponseBytes: Int,
)

/** Splits a request's units into requests that each fit the unit and byte limits. */
private class Batches(request: ModelRequest, limits: ModelWorkerLimits) {
    val batches: List<List<ModelUnit>>

    /** Units too large to send even alone. They are reported as failed. */
    val oversizedUnitIds: Set<Int>

    init {
        val none = emptyList<ModelUnit>()
        val overhead = PythonModelWorkers.encodeLine(ModelWorkerProtocol.request(REQUEST_ID_SHAPE, request, none)).size
        val built = mutableListOf<List<ModelUnit>>()
        val oversized = mutableSetOf<Int>()
        var current = mutableListOf<ModelUnit>()
        var currentBytes = overhead

        for (unit in request.units) {
            // One more for the comma that separates it from the unit before.
            val unitBytes = PythonModelWorkers.encodeLine(ModelWorkerProtocol.unit(unit)).size + 1
            if (overhead + unitBytes > limits.maxRequestBytes) {
                oversized += unit.unitId
                continue
            }
            val isFull = current.size >= limits.maxUnitsPerRequest || currentBytes + unitBytes > limits.maxRequestBytes
            if (isFull && current.isNotEmpty()) {
                built += current
                current = mutableListOf()
                currentBytes = overhead
            }
            current += unit
            currentBytes += unitBytes
        }
        if (current.isNotEmpty()) {
            built += current
        }
        batches = built
        oversizedUnitIds = oversized
    }

    private companion object {
        // Only its length matters: a request id is always a UUID in text.
        const val REQUEST_ID_SHAPE = "00000000-0000-0000-0000-000000000000"
    }
}

/** Counts failed processes over a moving window and refuses a replacement once too many have failed. */
internal class RestartBudget(private val budget: Int, private val windowMillis: Long) {
    private val failures = ArrayDeque<Long>()

    @Synchronized
    fun recordFailure() {
        failures.addLast(System.currentTimeMillis())
    }

    @Synchronized
    fun allowsStart(): Boolean {
        val now = System.currentTimeMillis()
        while (failures.isNotEmpty() && now - failures.first() > windowMillis) {
            failures.removeFirst()
        }
        return failures.size <= budget
    }
}
