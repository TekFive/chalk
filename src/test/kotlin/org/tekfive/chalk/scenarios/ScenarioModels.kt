package org.tekfive.chalk.scenarios

import org.tekfive.chalk.classification.model.PythonModelWorkers
import org.tekfive.ack.configuration.AckRegistry
import org.tekfive.ack.sources.EnvironmentVariableSource

/**
 * One pool of model workers for the whole test run. Loading the three models takes longer than every other part
 * of a scenario, so the pool is started once and stopped when the tests end.
 *
 * A scenario that asks a model is marked with [NeedsModels] and runs only where the models are installed.
 */
object ScenarioModels {
    /** The setting that names the interpreter with the worker's packages. The model scenarios run when it is set. */
    const val INTERPRETER_SETTING = "CLASSIFICATION_MODEL_PYTHON_EXECUTABLE"

    private val workers: PythonModelWorkers by lazy { start() }

    fun workers(): PythonModelWorkers {
        return workers
    }

    private fun start(): PythonModelWorkers {
        AckRegistry.addSource(EnvironmentVariableSource)
        val pool = PythonModelWorkers()
        Runtime.getRuntime().addShutdownHook(Thread({ pool.close() }, "ScenarioModels[close]"))
        return pool
    }
}
