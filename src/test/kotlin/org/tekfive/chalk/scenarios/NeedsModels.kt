package org.tekfive.chalk.scenarios

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * Marks a scenario that asks a language model. It is skipped unless the environment names the Python interpreter
 * that has the worker's packages and models, so the other scenarios run on a machine without them.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@EnabledIfEnvironmentVariable(named = ScenarioModels.INTERPRETER_SETTING, matches = ".+")
annotation class NeedsModels
