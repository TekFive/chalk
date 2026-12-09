package org.tekfive.chalk.classification.model

import org.tekfive.jfk.Json
import org.tekfive.jfk.JsonArray
import org.tekfive.jfk.JsonObject
import org.tekfive.jfk.JsonParseException
import org.tekfive.jfk.JsonValue
import org.tekfive.jfk.json

/**
 * The messages exchanged with a model worker process: one JSON object per line, one answer per request.
 *
 * Nothing in an answer is trusted. Every field is checked against the request before it is used, and a failure
 * message here is always fixed text, because a worker's own words could hold the text it was examining.
 */
internal object ModelWorkerProtocol {
    const val VERSION = 1
    private const val INITIALIZATION_FAILED = "INITIALIZATION_FAILED"
    private val ERROR_NAME = Regex("[A-Za-z_][A-Za-z0-9_.]{0,127}")
    private val DIGEST = Regex("[0-9a-f]{64}")

    /** The answer is not a valid message. The worker that sent it is not used again. */
    class Violation(message: String) : RuntimeException(message)

    /** The worker read the request and declined it. The worker itself is still sound. */
    class Rejected(message: String) : RuntimeException(message)

    /** An answer with its positions already converted to positions in the JVM's text. */
    class Answer(
        val matches: List<ModelMatch>,
        /** For each unit the model failed on, the class name of the worker's error. */
        val failedUnits: Map<Int, String>,
    )

    fun request(requestId: String, request: ModelRequest, units: List<ModelUnit>): JsonObject {
        val unitObjects = units.map { unit(it) }
        return json {
            "version" set VERSION
            "requestId" set requestId
            "model" set request.modelKey
            "candidateThreshold" set request.candidateThreshold
            "labels" set request.labels
            "units" set unitObjects
        }
    }

    fun unit(unit: ModelUnit): JsonObject {
        return json {
            "unitId" set unit.unitId
            "text" set unit.text
        }
    }

    fun closeMessage(): JsonObject {
        return json {
            "version" set VERSION
            "close" set true
        }
    }

    /**
     * Reads the first line a worker writes and returns the digest of the manifest it loaded.
     *
     * @throws Violation if the worker did not start cleanly.
     */
    fun readyManifestDigest(line: String): String {
        val message = parseObject(line)
        if (message["version"].int != VERSION) {
            throw Violation("The model worker speaks another protocol version.")
        }
        if (message["errorCode"].string == INITIALIZATION_FAILED) {
            throw Violation("The model worker could not start. Check its manifest and its Python packages.")
        }
        if (message["ready"].boolean != true) {
            throw Violation("The model worker did not report ready.")
        }
        val digest = message["manifestDigest"].string
        if (digest == null || !DIGEST.matches(digest)) {
            throw Violation("The model worker did not report its manifest.")
        }
        return digest
    }

    /**
     * @throws Violation if the line is not a valid answer to this request.
     * @throws Rejected if the worker declined the request.
     */
    fun parseAnswer(line: String, requestId: String, units: List<ModelUnit>): Answer {
        val message = parseObject(line)
        if (message["version"].int != VERSION) {
            throw Violation("The answer has another protocol version.")
        }
        if (message["requestId"].string != requestId) {
            throw Violation("The answer is not for this request.")
        }
        if (!message["error"].isNull) {
            throw Rejected("The model worker declined the request: ${errorName(message)}.")
        }

        val texts = HashMap<Int, String>()
        for (unit in units) {
            texts[unit.unitId] = unit.text
        }
        val offsets = HashMap<Int, CodePointOffsets>()

        val matches = mutableListOf<ModelMatch>()
        for (item in requiredArray(message, "results")) {
            val result = item.obj
                ?: throw Violation("A result is not an object.")
            val unitId = knownUnitId(result["unitId"], texts)
            val unitOffsets = offsets.getOrPut(unitId) { CodePointOffsets(texts.getValue(unitId)) }
            val label = result["label"].string
                ?: throw Violation("A result has no label.")
            matches += match(result, unitId, unitOffsets, label)
        }

        val failedUnits = HashMap<Int, String>()
        for (item in requiredArray(message, "failedUnits")) {
            val failed = item.obj
                ?: throw Violation("A failed unit is not an object.")
            failedUnits[knownUnitId(failed["unitId"], texts)] = errorName(failed)
        }
        return Answer(matches, failedUnits)
    }

    private fun match(result: JsonObject, unitId: Int, offsets: CodePointOffsets, label: String): ModelMatch {
        val start = result["start"].int
            ?: throw Violation("A result has no start.")
        val end = result["end"].int
            ?: throw Violation("A result has no end.")
        if (start >= end) {
            throw Violation("A result ends before it starts.")
        }
        val score = result["score"].double
            ?: throw Violation("A result has no score.")
        if (score.isNaN() || score < 0.0 || score > 1.0) {
            throw Violation("A result has a score outside 0 to 1.")
        }
        try {
            return ModelMatch(unitId, offsets.toUtf16(start), offsets.toUtf16(end), label, score)
        } catch (_: IllegalArgumentException) {
            throw Violation("A result is outside its unit's text.")
        }
    }

    /** The class name of a worker's error. Anything that is not shaped like a name is replaced, never passed on. */
    private fun errorName(message: JsonObject): String {
        val name = message["error"].string
        if (name == null || !ERROR_NAME.matches(name)) {
            return "error"
        }
        return name
    }

    private fun parseObject(line: String): JsonObject {
        // A parse error quotes the text it failed on, which may hold examined text, so it is not passed on.
        val parsed = try {
            Json.parse(line)
        } catch (_: JsonParseException) {
            throw Violation("A worker line is not JSON.")
        }
        return parsed as? JsonObject
            ?: throw Violation("A worker line is not a JSON object.")
    }

    private fun requiredArray(message: JsonObject, field: String): JsonArray {
        return message[field].array
            ?: throw Violation("The answer has no list of $field.")
    }

    private fun knownUnitId(value: JsonValue, texts: Map<Int, String>): Int {
        val unitId = value.int
            ?: throw Violation("A unit id is not a whole number.")
        if (!texts.containsKey(unitId)) {
            throw Violation("A unit id was not in the request.")
        }
        return unitId
    }
}
