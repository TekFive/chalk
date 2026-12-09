package org.tekfive.chalk.classification.model

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException

/** Starts the worker as the default launcher does, with one more variable, as a sandbox wrapper could. */
private class MarkingLauncher : WorkerLauncher() {
    val launches = mutableListOf<WorkerLaunch>()

    override fun start(launch: WorkerLaunch): Process {
        launches.add(launch)
        val marked = launch.environment + ("STARTED_BY_HOST" to "1")
        return DirectWorkerLauncher.start(WorkerLaunch(launch.command, launch.workingDirectory, marked))
    }
}

private object RefusingLauncher : WorkerLauncher() {
    override fun start(launch: WorkerLaunch): Process {
        throw IOException("the sandbox is not installed")
    }
}

class PythonModelWorkersTest {
    private var pool: PythonModelWorkers? = null

    @BeforeEach
    fun requirePython() {
        assumeTrue(StubWorker.isAvailable, "python3 3.10 or newer is needed to run the worker")
    }

    @AfterEach
    fun close() {
        pool?.close()
    }

    private fun started(workers: PythonModelWorkers): PythonModelWorkers {
        pool = workers
        return workers
    }

    private fun request(vararg texts: String): ModelRequest {
        val units = texts.mapIndexed { index, text -> ModelUnit(index, text) }
        return ModelRequest("spacy", 0.5, emptyList(), units)
    }

    private fun spans(analysis: ModelAnalysis): List<String> {
        return analysis.matches.map { "${it.unitId}:${it.start}-${it.end}:${it.label}:${it.score}" }
    }

    @Test
    fun `a match is reported where the JVM counts it`() {
        val workers = started(StubWorker.pool())

        // The face is one position to Python and two to the JVM. The second text has line breaks inside it.
        val analysis = workers.analyze(request("😀 Alice", "nobody\r\nAlice and Alice", "nothing here"))

        assertEquals(
            listOf("0:3-8:PERSON:0.85", "1:8-13:PERSON:0.85", "1:18-23:PERSON:0.85"),
            spans(analysis),
        )
        assertEquals(emptySet<Int>(), analysis.failedUnitIds)
    }

    @Test
    fun `a value the model fails on is listed and the others are still examined`() {
        val workers = started(StubWorker.pool())

        val analysis = workers.analyze(request("raise", "Alice"))

        assertEquals(setOf(0), analysis.failedUnitIds)
        assertEquals(listOf("1:0-5:PERSON:0.85"), spans(analysis))
    }

    @Test
    fun `a worker that exits fails the request and is replaced for the next`() {
        val workers = started(StubWorker.pool())

        assertThrows(ModelUnavailable::class.java) { workers.analyze(request("exit")) }

        assertEquals(listOf("0:0-5:PERSON:0.85"), spans(workers.analyze(request("Alice"))))
    }

    @Test
    fun `a worker that does not answer in time is stopped and replaced`() {
        val workers = started(StubWorker.pool(requestDeadlineSeconds = 1))

        assertThrows(ModelUnavailable::class.java) { workers.analyze(request("hang")) }

        assertEquals(listOf("0:0-5:PERSON:0.85"), spans(workers.analyze(request("Alice"))))
    }

    @Test
    fun `an answer that is not a message or is too large is refused`() {
        val workers = started(StubWorker.pool())

        assertThrows(ModelUnavailable::class.java) { workers.analyze(request("garbage")) }
        assertThrows(ModelUnavailable::class.java) { workers.analyze(request("flood")) }

        assertEquals(listOf("0:0-5:PERSON:0.85"), spans(workers.analyze(request("Alice"))))
    }

    @Test
    fun `workers stop being replaced once too many have failed`() {
        val workers = started(StubWorker.pool(restartBudget = 1))
        assertThrows(ModelUnavailable::class.java) { workers.analyze(request("exit")) }
        assertThrows(ModelUnavailable::class.java) { workers.analyze(request("exit")) }

        val refused = assertThrows(ModelUnavailable::class.java) { workers.analyze(request("Alice")) }

        assertEquals("Too many model worker processes failed. None is started for now.", refused.message)
    }

    @Test
    fun `values that do not fit one request are sent in several`() {
        val workers = started(StubWorker.pool(maxUnitsPerRequest = 2, maxRequestBytes = 400))
        val tooLarge = "Alice ".repeat(100)

        val analysis = workers.analyze(request("Alice", "Alice", tooLarge, "Alice", "no one", "Alice"))

        assertEquals(setOf(0, 1, 3, 5), analysis.matches.map { it.unitId }.toSet())
        assertEquals(setOf(2), analysis.failedUnitIds)
    }

    @Test
    fun `a worker is given no setting of the application beyond what it needs`() {
        val workers = started(StubWorker.pool())
        // Any variable the test's own process has and a worker has no use for.
        val unneeded = listOf("USER", "LOGNAME", "PWD", "SHELL", "JAVA_HOME").firstOrNull { System.getenv(it) != null }
        assumeTrue(unneeded != null, "none of the usual variables is set here")

        val analysis = workers.analyze(request("env HF_HUB_OFFLINE TRANSFORMERS_OFFLINE $unneeded"))

        // Two matches: the two offline switches the pool sets. The application's own variable is not passed on.
        assertEquals(listOf("0:4-18:SET:0.85", "0:19-39:SET:0.85"), spans(analysis))
    }

    @Test
    fun `a launcher the application supplies starts the worker and may change what it is given`() {
        val launcher = MarkingLauncher()
        val workers = started(StubWorker.pool(launcher = launcher))

        val analysis = workers.analyze(request("env STARTED_BY_HOST HF_HUB_OFFLINE"))

        assertEquals(listOf("0:4-19:SET:0.85", "0:20-34:SET:0.85"), spans(analysis))
        assertEquals("python3", launcher.launches.single().command.first())
        assertEquals("1", launcher.launches.single().environment["TRANSFORMERS_OFFLINE"])
    }

    @Test
    fun `a launcher that cannot start a worker fails the request`() {
        val workers = started(StubWorker.pool(launcher = RefusingLauncher))

        assertThrows(ModelUnavailable::class.java) { workers.analyze(request("Alice")) }
    }

    @Test
    fun `a worker that loaded another manifest is not used`() {
        val workers = started(StubWorker.pool(manifestDigest = "0".repeat(64)))

        assertThrows(ModelUnavailable::class.java) { workers.analyze(request("Alice")) }
    }

    @Test
    fun `a closed pool refuses requests`() {
        val workers = started(StubWorker.pool())
        assertTrue(workers.analyze(request("Alice")).matches.isNotEmpty())

        workers.close()

        val refused = assertThrows(ModelUnavailable::class.java) { workers.analyze(request("Alice")) }
        assertEquals("The model workers are shut down.", refused.message)
        assertFalse(refused.message.orEmpty().contains("Alice"))
    }
}
