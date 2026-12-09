package org.tekfive.chalk.classification.model

import java.io.IOException
import java.nio.file.Path

/** What it takes to start one model worker. */
class WorkerLaunch(
    /** The Python interpreter, the worker's script, and its arguments. */
    val command: List<String>,
    val workingDirectory: Path,
    /**
     * Every environment variable the worker may have. It holds what Python and the model libraries read, and
     * the switches that stop them from downloading. Nothing else of the application's environment, which can hold
     * passwords and keys, belongs in the worker.
     */
    val environment: Map<String, String>,
)

/**
 * Starts model worker processes. An application supplies its own to run the worker under its own controls, such
 * as a sandbox with no network and a read-only file system.
 *
 * The worker examines the most sensitive text the system holds and runs large third-party libraries. A launcher
 * may restrict the process further than [WorkerLaunch] asks. It must not give it more.
 */
abstract class WorkerLauncher {
    /**
     * Starts the process [launch] describes. The pool writes request lines to its standard input and reads answer
     * lines from its standard output, so a launcher that wraps the command must pass both through unchanged and
     * must end the worker when the returned process is destroyed.
     *
     * @throws IOException if the process cannot be started.
     */
    abstract fun start(launch: WorkerLaunch): Process
}

/** Runs the worker as a child of the application, with the environment of the launch and nothing more. */
object DirectWorkerLauncher : WorkerLauncher() {
    override fun start(launch: WorkerLaunch): Process {
        val builder = ProcessBuilder(launch.command).directory(launch.workingDirectory.toFile())
        builder.redirectErrorStream(false)
        val environment = builder.environment()
        environment.clear()
        environment.putAll(launch.environment)
        return builder.start()
    }
}
