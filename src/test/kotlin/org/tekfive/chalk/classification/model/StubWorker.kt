package org.tekfive.chalk.classification.model

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The real worker script with a stand-in for spaCy beside it, so a pool can be tested with no model installed.
 * The stand-in finds the word "Alice" and misbehaves when given certain texts.
 */
object StubWorker {
    private const val PYTHON = "python3"
    private const val MEBIBYTE = 1024 * 1024

    val isAvailable: Boolean by lazy { hasPython() }

    private val directory: Path by lazy { install() }

    val manifest: Path
        get() = directory.resolve("model_worker/models.json")

    fun pool(
        requestDeadlineSeconds: Long = 30,
        restartBudget: Int = 3,
        maxUnitsPerRequest: Int = 500,
        maxRequestBytes: Int = 4 * MEBIBYTE,
        maxResponseBytes: Int = 100_000,
        manifestDigest: String = ModelWorkerFiles.manifestDigest(manifest),
        launcher: WorkerLauncher = DirectWorkerLauncher,
    ): PythonModelWorkers {
        val script = directory.resolve("model_worker/model_worker.py")
        val limits = ModelWorkerLimits(
            workerCount = 1,
            workerWaitSeconds = 5,
            startupDeadlineSeconds = 30,
            requestDeadlineSeconds = requestDeadlineSeconds,
            restartBudget = restartBudget,
            restartWindowSeconds = 600,
            maxUnitsPerRequest = maxUnitsPerRequest,
            maxRequestBytes = maxRequestBytes,
            maxResponseBytes = maxResponseBytes,
        )
        val command = listOf(PYTHON, script.toString(), "--manifest", manifest.toString())
        return PythonModelWorkers(command, directory, manifestDigest, limits, launcher)
    }

    private fun hasPython(): Boolean {
        return try {
            val check = "import sys; sys.exit(0 if sys.version_info >= (3, 10) else 1)"
            val process = ProcessBuilder(PYTHON, "-c", check).redirectErrorStream(true).start()
            process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0
        } catch (_: IOException) {
            false
        }
    }

    private fun install(): Path {
        val root = Files.createTempDirectory("model-worker-stub")
        Runtime.getRuntime().addShutdownHook(Thread { root.toFile().deleteRecursively() })
        val worker = Files.createDirectories(root.resolve("model_worker"))
        for (name in listOf("model_worker.py", "model_manifest.py")) {
            Files.copy(Path.of("src/main/python/model_worker", name), worker.resolve(name))
        }
        // The script's own directory is the first place Python looks, so this stands in for the real package.
        val spacy = Files.createDirectories(worker.resolve("spacy"))
        Files.copy(Path.of("src/test/resources/model_worker_stub/spacy/__init__.py"), spacy.resolve("__init__.py"))
        Files.writeString(worker.resolve("models.json"), """{"spacy": {"library": "spacy", "model": "stub"}}""")
        return root
    }
}
