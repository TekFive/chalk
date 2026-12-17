package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataClassifier
import org.tekfive.chalk.classification.model.AnswerShape
import org.tekfive.chalk.classification.model.ModelMatch
import org.tekfive.chalk.classification.model.ModelProvider
import org.tekfive.chalk.classification.model.ModelRequest
import org.tekfive.chalk.classification.model.ModelUnavailable
import org.tekfive.chalk.classification.model.ModelUnit
import org.slf4j.LoggerFactory
import org.tekfive.ack.Ack
import java.time.Clock

/**
 * Classifies content with one published or archived pipeline version. It runs each stage over the content in turn
 * and states a data type when a match's score reaches the stage's threshold. In a model stage the score is the
 * model's.
 *
 * Content is given as values by path, as parts that each say what kind of content they are, or a few parts at a
 * time through [begin].
 *
 * Text of any length is examined, a long one in overlapping pieces. A pattern that hits its limits or a model
 * that gives no answer leaves the result marked incomplete, and the inspection's coverage says which parts were
 * affected. An instance can be shared between threads.
 *
 * @throws IllegalStateException if the version is a [PipelineVersionStatus.DRAFT], was changed after it was
 * published, or [models] runs a different set of models than the version was published with.
 * @throws IllegalArgumentException if the version has a model stage and no [models] is given.
 *
 * With a [cache], a part whose content was examined before under this version takes its findings from the cache.
 */
class PipelineClassifier internal constructor(
    definition: PipelineDefinition,
    private val digest: String,
    private val clock: Clock,
    private val models: ModelProvider? = null,
    private val cache: FindingsCache? = null,
) : DataClassifier {
    private val pipeline = CompiledPipeline(definition)
    private val examiner = PartExaminer(pipeline)

    init {
        for (stage in pipeline.stages) {
            val model = stage.model
                ?: continue
            val provider = requireNotNull(models) { "Stage '${stage.name}' asks a model and no provider was given." }
            check(provider.manifestDigest == model.manifestDigest) {
                "The model manifest differs from the one stage '${stage.name}' was published with. Publish the " +
                    "pipeline again."
            }
        }
    }

    constructor(
        version: PipelineVersion,
        clock: Clock = Clock.systemUTC(),
        models: ModelProvider? = null,
        cache: FindingsCache? = null,
    ) : this(validatedDefinition(version), validatedDigest(version), clock, models, cache)

    override fun classify(values: Map<String, String>): ClassifiedData {
        return inspect(values).classified
    }

    /**
     * Classifies [values] as [classify] does, and also returns where in each value every data type was found and
     * how many times. Each value is examined as a field of a record. Nothing returned holds a value or a part of
     * one.
     */
    fun inspect(values: Map<String, String>, receiver: FoundValueReceiver? = null): Inspection {
        return inspect(values.map { ContentPart(it.key, it.value) }, receiver)
    }

    /**
     * Classifies [parts], each as the kind of content it says it is. [receiver] is handed the text of each value
     * a pattern finds.
     */
    fun inspect(parts: List<ContentPart>, receiver: FoundValueReceiver? = null): Inspection {
        val examination = begin(receiver)
        examination.add(parts)
        return examination.finish()
    }

    /**
     * Decides what each column of [table] holds. A long column of short values is decided from a sample of its
     * cells, so a data type that appears in few of them can be missed. A column of free text is examined whole.
     * The result says which columns were sampled.
     */
    fun inspectTable(table: TableContent): TableInspection {
        return TableExaminer(this).inspect(table)
    }

    /**
     * Starts an examination that takes its content a few parts at a time. [receiver] is handed the text of each
     * value a pattern finds, as its part is added.
     */
    fun begin(receiver: FoundValueReceiver? = null): Examination {
        return Examination(this, digest, clock.instant(), maxSpansPerFinding(), maxGapsReported(), receiver)
    }

    /** The score of a marking that a second page or a second kind of marking confirms. */
    internal fun corroborated(score: Double): Double {
        return minOf(maxOf(score + pipeline.contextBoost, pipeline.contextFloor), MAX_SCORE)
    }

    /** Runs every stage over [parts] and returns each part with what was found in it. */
    internal fun examine(parts: List<ContentPart>): List<ExaminedPart> {
        val examined = parts.map { examiner.open(it) }
        val fresh = examined.filter { !isRestored(it) }
        for (stage in pipeline.stages) {
            val model = stage.model
            if (model != null) {
                askModel(stage, model, fresh)
            } else {
                for (one in fresh) {
                    examiner.examine(stage, one)
                }
            }
        }
        for (one in fresh) {
            examiner.settleNames(one)
            // A part with a gap is examined again next time, when the stage that failed may run.
            if (one.findings.gaps.isEmpty()) {
                cache?.keep(digest, one.part, one.findings.stored())
            }
        }
        return examined
    }

    /** Fills in the part's findings from the cache. False when the cache has none, or there is no cache. */
    private fun isRestored(examined: ExaminedPart): Boolean {
        val stored = cache?.find(digest, examined.part)
            ?: return false
        examined.findings.restore(stored)
        return true
    }

    /** Sends every piece a model can read to the stage's model and keeps what it finds. */
    private fun askModel(stage: CompiledStage, model: CompiledModel, parts: List<ExaminedPart>) {
        val provider = models
            ?: return
        val asked = mutableListOf<Asked>()
        for (examined in parts) {
            if (examined.part.kind.isReadByModels) {
                asked += examined.pieces.map { Asked(examined, it) }
            }
        }
        if (asked.isEmpty()) {
            return
        }
        val units = asked.mapIndexed { index, one -> ModelUnit(index, one.piece.text) }

        val analysis = try {
            provider.analyze(ModelRequest(model.key, model.candidateThreshold, model.promptLabels, units))
        } catch (e: ModelUnavailable) {
            // The message is fixed text. It never holds a value.
            log.warn("Stage '{}' did not run: {}", stage.name, e.message)
            for (one in asked) {
                one.examined.findings.gaps += GapReason.MODEL_UNAVAILABLE
            }
            return
        }
        for (unitId in analysis.failedUnitIds) {
            asked.getOrNull(unitId)?.examined?.findings?.gaps?.add(GapReason.MODEL_FAILED)
        }

        for (match in analysis.matches) {
            val one = asked.getOrNull(match.unitId)
            val dataTypeIds = model.dataTypeIdsByLabel[match.label]
            // A model reports labels the stage does not act on. They are passed over.
            if (one == null || dataTypeIds == null || match.unitId in analysis.failedUnitIds) {
                continue
            }
            if (one.piece.isRepeat(match.end) || match.score < stage.scoreThreshold) {
                continue
            }
            // A model labels whatever it is shown. An answer that cannot be what its label says is passed over.
            val shape = model.shapeByLabel[match.label] ?: AnswerShape.ANY
            if (!shape.accepts(textOf(one.piece, match))) {
                continue
            }
            val detector = "${model.key}/${match.label}"
            val start = one.piece.offset + match.start
            val end = one.piece.offset + match.end
            for (dataTypeId in dataTypeIds) {
                one.examined.findings.places += FoundPlace(dataTypeId, detector, match.score, start, end)
            }
        }
    }

    private fun textOf(piece: Piece, match: ModelMatch): String {
        val start = match.start.coerceIn(0, piece.text.length)
        return piece.text.substring(start, match.end.coerceIn(start, piece.text.length))
    }

    /** One piece sent to a model, and the part it belongs to. */
    private class Asked(val examined: ExaminedPart, val piece: Piece)

    companion object {
        private val log = LoggerFactory.getLogger(PipelineClassifier::class.java)

        private const val MAX_SCORE = 1.0

        private fun validatedDefinition(version: PipelineVersion): PipelineDefinition {
            check(version.status != PipelineVersionStatus.DRAFT) {
                "A draft pipeline version cannot be used for classification until it is published."
            }
            return version.read()
        }

        private fun validatedDigest(version: PipelineVersion): String {
            return checkNotNull(version.digest) {
                "Pipeline version ${version.id} has no digest."
            }
        }

        private val maxSpansPerFinding = Ack.int(
            "CLASSIFICATION_MAX_SPANS_PER_FINDING",
            100,
            min = 1,
            description = "Most places kept for one data type at one path. More are counted and not kept.",
        )

        private val maxGapsReported = Ack.int(
            "CLASSIFICATION_MAX_GAPS_REPORTED",
            100,
            min = 1,
            description = "Most parts an inspection names as not fully examined. More are counted and not named.",
        )
    }
}
