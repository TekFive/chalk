package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.model.AnswerShape
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.tekfive.chalk.classification.recognizer.Recognizer
import org.tekfive.chalk.classification.recognizer.RecognizerKind
import org.tekfive.chalk.classification.recognizer.ScoredPattern
import org.tekfive.chalk.classification.recognizer.Validator
import java.util.UUID
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

internal class CompiledPattern(
    val name: String,
    val pattern: Pattern,
    val score: Double,
    val wholeValue: Boolean,
) {
    /** True when the expression has a group named `tokens`, which holds what a marking names. */
    val hasTokens: Boolean = pattern.namedGroups().containsKey(TOKENS_GROUP)

    companion object {
        const val TOKENS_GROUP = "tokens"
    }
}

internal class CompiledRecognizer(
    val name: String,
    val readsFieldName: Boolean,
    /** True when each pattern must match a whole line of the text. */
    val readsLines: Boolean,
    val validator: Validator?,
    val patterns: List<CompiledPattern>,
    private val appliesTo: Set<ContentKind>,
) {
    fun reads(kind: ContentKind): Boolean {
        if (readsFieldName && !kind.hasFieldName) {
            return false
        }
        return appliesTo.isEmpty() || kind in appliesTo
    }
}

internal class CompiledDataType(
    val dataTypeId: UUID,
    val contextTerms: List<String>,
    val counterTerms: List<String>,
    val recognizers: List<CompiledRecognizer>,
)

internal class CompiledLabel(
    val labelId: UUID,
    val recognizers: List<CompiledRecognizer>,
)

/** A model stage's model, with its labels arranged for looking up the data types of a match. */
internal class CompiledModel(
    val key: String,
    val candidateThreshold: Double,
    val manifestDigest: String,
    /** The labels sent to a prompted model. Empty for a model with a fixed set of labels. */
    val promptLabels: List<String>,
    val dataTypeIdsByLabel: Map<String, List<UUID>>,
    val shapeByLabel: Map<String, AnswerShape>,
)

internal class CompiledStage(
    val name: String,
    val scoreThreshold: Double,
    val dataTypes: List<CompiledDataType>,
    val model: CompiledModel?,
    val labels: List<CompiledLabel>,
)

/**
 * A pipeline definition with every regular expression compiled, ready to run.
 *
 * @throws IllegalArgumentException if a score is outside 0 to 1, an expression is too long or does not compile, or
 * a stage does not fit its kind.
 */
internal class CompiledPipeline(definition: PipelineDefinition) {
    val contextWindow = definition.contextWindow
    val contextBoost = definition.contextBoost
    val contextFloor = definition.contextFloor
    val stages: List<CompiledStage> = definition.stages.map { compile(it) }

    private fun compile(stage: StageDefinition): CompiledStage {
        require(stage.scoreThreshold in 0.0..1.0) { "Stage '${stage.name}' has a threshold outside 0 to 1." }
        val model = when (stage.kind) {
            StageKind.RECOGNIZERS -> {
                require(stage.model == null) { "Stage '${stage.name}' runs recognizers and names a model." }
                null
            }
            StageKind.MODEL -> {
                require(stage.dataTypes.isEmpty()) { "Model stage '${stage.name}' lists recognizers." }
                compile(stage.name, requireNotNull(stage.model) { "Model stage '${stage.name}' names no model." })
            }
            StageKind.MARKINGS -> {
                require(stage.dataTypes.isEmpty()) { "Markings stage '${stage.name}' lists data types." }
                require(stage.model == null) { "Markings stage '${stage.name}' names a model." }
                null
            }
        }
        require(stage.kind == StageKind.MARKINGS || stage.labels.isEmpty()) {
            "Stage '${stage.name}' lists labels and is not a markings stage."
        }

        val dataTypes = mutableListOf<CompiledDataType>()
        for (dataType in stage.dataTypes) {
            for (recognizer in dataType.recognizers) {
                require(recognizer.kind != RecognizerKind.MARKING) {
                    "Recognizer '${recognizer.name}' reads markings, which state a label and not a data type."
                }
            }
            val recognizers = dataType.recognizers.map { compile(it) }
            val contextTerms = dataType.contextTerms.map { it.lowercase() }
            val counterTerms = dataType.counterTerms.map { it.lowercase() }
            dataTypes += CompiledDataType(dataType.dataTypeId, contextTerms, counterTerms, recognizers)
        }
        val labels = mutableListOf<CompiledLabel>()
        for (label in stage.labels) {
            for (recognizer in label.recognizers) {
                require(recognizer.kind != RecognizerKind.FIELD_NAME) {
                    "Recognizer '${recognizer.name}' reads a field name, which cannot state a label."
                }
            }
            labels += CompiledLabel(label.labelId, label.recognizers.map { compile(it) })
        }
        return CompiledStage(stage.name, stage.scoreThreshold, dataTypes, model, labels)
    }

    private fun compile(stageName: String, model: StageModel): CompiledModel {
        require(model.candidateThreshold in 0.0..1.0) { "Model stage '$stageName' has a threshold outside 0 to 1." }
        require(model.labels.isNotEmpty()) { "Model stage '$stageName' has no labels." }
        val dataTypeIdsByLabel = LinkedHashMap<String, MutableList<UUID>>()
        val shapeByLabel = HashMap<String, AnswerShape>()
        for (label in model.labels) {
            require(label.label.isNotBlank()) { "Model stage '$stageName' has a blank label." }
            dataTypeIdsByLabel.getOrPut(label.label) { mutableListOf() } += label.dataTypeId
            shapeByLabel[label.label] = label.shape
        }
        val promptLabels = if (model.isPrompted) {
            dataTypeIdsByLabel.keys.toList()
        } else {
            emptyList()
        }
        return CompiledModel(
            key = model.key,
            candidateThreshold = model.candidateThreshold,
            manifestDigest = model.manifestDigest,
            promptLabels = promptLabels,
            dataTypeIdsByLabel = dataTypeIdsByLabel,
            shapeByLabel = shapeByLabel,
        )
    }

    private fun compile(recognizer: Recognizer): CompiledRecognizer {
        val patterns = when (recognizer.kind) {
            RecognizerKind.DENY_LIST -> listOfNotNull(termsPattern(recognizer))
            RecognizerKind.PATTERN, RecognizerKind.FIELD_NAME, RecognizerKind.MARKING ->
                recognizer.patterns.map { compile(recognizer, it) }
        }
        return CompiledRecognizer(
            name = recognizer.name,
            readsFieldName = recognizer.kind == RecognizerKind.FIELD_NAME,
            readsLines = recognizer.kind == RecognizerKind.MARKING,
            validator = recognizer.validator,
            patterns = patterns,
            appliesTo = recognizer.appliesTo.toSet(),
        )
    }

    private fun compile(recognizer: Recognizer, pattern: ScoredPattern): CompiledPattern {
        val label = "${recognizer.name}/${pattern.name}"
        require(pattern.score in 0.0..1.0) { "Pattern '$label' has a score outside 0 to 1." }
        val regex = if (recognizer.kind == RecognizerKind.FIELD_NAME) {
            // A field name is read as words with one space between them. A rule matches from the start of a
            // word, so `uri` is not found inside `security`.
            "(?<![^ ])(?:${pattern.regex})"
        } else {
            pattern.regex
        }
        return CompiledPattern(pattern.name, compile(label, regex), pattern.score, pattern.wholeValue)
    }

    /** One expression that matches any of the recognizer's terms as a whole word or phrase. */
    private fun termsPattern(recognizer: Recognizer): CompiledPattern? {
        val terms = recognizer.terms.filter { it.isNotEmpty() }
        if (terms.isEmpty()) {
            return null
        }
        require(recognizer.termScore in 0.0..1.0) { "Recognizer '${recognizer.name}' has a score outside 0 to 1." }
        val alternatives = terms.joinToString("|") { Pattern.quote(it) }
        val regex = "(?:^|(?<=\\W))(?:$alternatives)(?:(?=\\W)|$)"
        return CompiledPattern(TERMS_PATTERN_NAME, compile(recognizer.name, regex), recognizer.termScore, false)
    }

    private fun compile(label: String, regex: String): Pattern {
        require(regex.length <= MAX_REGEX_LENGTH) { "The expression of '$label' is too long." }
        try {
            return Pattern.compile(regex, FLAGS)
        } catch (_: PatternSyntaxException) {
            // The exception quotes the expression, which is of no use to the caller, so it is not passed on.
            throw IllegalArgumentException("The expression of '$label' does not compile.")
        }
    }

    private companion object {
        const val TERMS_PATTERN_NAME = "terms"
        const val MAX_REGEX_LENGTH = 50_000

        // Every expression in the catalog is written for these flags. An expression that needs otherwise turns
        // a flag off itself, for example with `(?-i)`.
        const val FLAGS = Pattern.DOTALL or
            Pattern.MULTILINE or
            Pattern.CASE_INSENSITIVE or
            Pattern.UNICODE_CASE or
            Pattern.UNICODE_CHARACTER_CLASS
    }
}
