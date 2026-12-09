package org.tekfive.chalk.classification.model

/** One value for a model to examine. The answer refers to it by [unitId]. */
class ModelUnit(
    val unitId: Int,
    val text: String,
)

class ModelRequest(
    /** The model's key in the worker's manifest. */
    val modelKey: String,
    val candidateThreshold: Double,
    /** The labels a prompted model looks for. Empty for a model with a fixed set of labels. */
    val labels: List<String>,
    val units: List<ModelUnit>,
)

/** One place a model found something. [start] and [end] are positions in the unit's text, end not included. */
class ModelMatch(
    val unitId: Int,
    val start: Int,
    val end: Int,
    val label: String,
    val score: Double,
)

class ModelAnalysis(
    val matches: List<ModelMatch>,
    /** The units the model could not examine. Nothing is reported for them. */
    val failedUnitIds: Set<Int>,
)

/** Runs language models over text. */
abstract class ModelProvider {
    /**
     * The SHA-256, in hex, of the manifest that says which models this provider runs. A pipeline version records
     * it, so a version never runs against a different set of models than it was published with.
     */
    abstract val manifestDigest: String

    /**
     * Examines every unit of [request] with one model. A unit the model fails on is listed in the answer and never
     * returned as if it held nothing.
     *
     * @throws ModelUnavailable if no answer could be had at all. The message never holds examined text.
     */
    abstract fun analyze(request: ModelRequest): ModelAnalysis
}

/** A model gave no answer: its worker timed out, crashed, refused the request, or could not be started. */
class ModelUnavailable(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
