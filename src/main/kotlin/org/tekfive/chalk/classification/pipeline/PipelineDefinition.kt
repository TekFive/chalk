package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.DataLabel
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.model.AnswerShape
import org.tekfive.chalk.classification.model.ModelUnavailable
import org.tekfive.chalk.classification.model.ModelWorkerFiles
import org.tekfive.chalk.classification.recognizer.Recognizer
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.tekfive.jfk.FromJsonObject
import org.tekfive.jfk.ToJsonObject
import org.tekfive.keep.db.db
import java.util.UUID

/**
 * One data type a stage looks for, with the recognizers, context terms and counter terms its template had when
 * frozen.
 */
class StageDataType(
    val dataTypeId: UUID,
    /** The name of the data type's template, kept so a stored definition can be read by a person. */
    val template: String,
    val contextTerms: List<String>,
    val recognizers: List<Recognizer>,
    val counterTerms: List<String> = emptyList(),
) : ToJsonObject {
    companion object : FromJsonObject<StageDataType>
}

/** One label a markings stage looks for, with the recognizers its template had when frozen. */
class StageLabel(
    val labelId: UUID,
    /** The name of the label's template, kept so a stored definition can be read by a person. */
    val template: String,
    val recognizers: List<Recognizer>,
) : ToJsonObject {
    companion object : FromJsonObject<StageLabel>
}

/**
 * One label a model stage acts on, and the data type a match with that label states. A match whose text does not
 * have the [shape] is passed over.
 */
class StageModelLabel(
    val label: String,
    val dataTypeId: UUID,
    /** The name of the data type's template, kept so a stored definition can be read by a person. */
    val template: String,
    val shape: AnswerShape = AnswerShape.ANY,
) : ToJsonObject {
    companion object : FromJsonObject<StageModelLabel>
}

/** The model a stage asks, as it was when frozen. */
class StageModel(
    /** The model's key in the worker's manifest. */
    val key: String,
    val candidateThreshold: Double,
    /** True when [labels] are also sent to the model as what to look for. */
    val isPrompted: Boolean,
    /** The SHA-256 of the worker's manifest. The stage runs only against a worker with this same manifest. */
    val manifestDigest: String,
    val labels: List<StageModelLabel>,
) : ToJsonObject {
    companion object : FromJsonObject<StageModel>
}

class StageDefinition(
    val name: String,
    val scoreThreshold: Double,
    /** What a [StageKind.RECOGNIZERS] stage looks for. Empty for a model stage. */
    val dataTypes: List<StageDataType>,
    val kind: StageKind = StageKind.RECOGNIZERS,
    /** What a [StageKind.MODEL] stage asks. Null for every other kind. */
    val model: StageModel? = null,
    /** What a [StageKind.MARKINGS] stage looks for. Empty for every other kind. */
    val labels: List<StageLabel> = emptyList(),
) : ToJsonObject {
    companion object : FromJsonObject<StageDefinition>
}

/**
 * Everything a pipeline needs to classify data, copied out of the pipeline's rows and the templates in code. A
 * published version stores this, so the version classifies the same way after the pipeline is edited or a
 * template's recognizers change in a later release.
 */
class PipelineDefinition(
    val pipelineId: UUID,
    val name: String,
    val contextWindow: Int,
    val contextBoost: Double,
    val contextFloor: Double,
    val stages: List<StageDefinition>,
) : ToJsonObject {
    companion object : FromJsonObject<PipelineDefinition> {
        /**
         * Reads [version]'s stages, context settings, the templates of their data types, and the models they ask.
         *
         * @throws IllegalStateException if [version]'s parent pipeline does not exist.
         * @throws IllegalArgumentException if a stage lists a data type it has no way to find: one with no
         * template, or for a model stage one the model does not know. Also if a markings stage finds no
         * label made from a template.
         * @throws ModelUnavailable if a model stage is frozen and the worker's manifest cannot be read.
         */
        fun of(version: PipelineVersion): PipelineDefinition {
            return db {
                val pipeline = checkNotNull(ClassificationPipeline.findById(version.pipelineId)) {
                    "Classification pipeline ${version.pipelineId} does not exist."
                }
                val stages = mutableListOf<StageDefinition>()
                for (stage in PipelineStage.findByVersion(version.id)) {
                    stages += when (stage.kind) {
                        StageKind.RECOGNIZERS ->
                            StageDefinition(stage.name, stage.scoreThreshold, stageDataTypes(stage))
                        StageKind.MODEL -> StageDefinition(
                            name = stage.name,
                            scoreThreshold = stage.scoreThreshold,
                            dataTypes = emptyList(),
                            kind = stage.kind,
                            model = stageModel(stage),
                        )
                        StageKind.MARKINGS -> StageDefinition(
                            name = stage.name,
                            scoreThreshold = stage.scoreThreshold,
                            dataTypes = emptyList(),
                            kind = stage.kind,
                            labels = stageLabels(stage),
                        )
                    }
                }
                PipelineDefinition(
                    pipelineId = version.pipelineId,
                    name = pipeline.name,
                    contextWindow = version.contextWindow,
                    contextBoost = version.contextBoost,
                    contextFloor = version.contextFloor,
                    stages = stages,
                )
            }
        }

        private fun stageDataTypes(stage: PipelineStage): List<StageDataType> {
            val listed = PipelineStage.dataTypeIds(stage.id)
            val dataTypes = if (listed.isEmpty()) {
                DataType.findWhere(DataType.template.isNotNull())
            } else {
                DataType.findWhere(DataType.id inList listed)
            }

            val frozen = mutableListOf<StageDataType>()
            // Sorted so that the same pipeline always freezes to the same text and digest.
            for (dataType in dataTypes.sortedBy { it.id.toString() }) {
                val template = requireNotNull(dataType.template) {
                    "Stage '${stage.name}' lists data type '${dataType.name}', which has no template to recognize it."
                }
                frozen += StageDataType(
                    dataTypeId = dataType.id,
                    template = template.name,
                    contextTerms = template.contextTerms,
                    recognizers = template.recognizers,
                    counterTerms = template.counterTerms,
                )
            }
            return frozen
        }

        private fun stageLabels(stage: PipelineStage): List<StageLabel> {
            val frozen = mutableListOf<StageLabel>()
            // Sorted so that the same pipeline always freezes to the same text and digest.
            for (label in DataLabel.findWhere(DataLabel.template.isNotNull()).sortedBy { it.id.toString() }) {
                val template = label.template
                    ?: continue
                frozen += StageLabel(label.id, template.name, template.recognizers)
            }
            require(frozen.isNotEmpty()) {
                "Stage '${stage.name}' has nothing to look for: no label made from a template is installed."
            }
            return frozen
        }

        private fun stageModel(stage: PipelineStage): StageModel {
            val model = requireNotNull(stage.model) { "Model stage '${stage.name}' names no model." }
            val listed = PipelineStage.dataTypeIds(stage.id)
            val known = model.labels.map { it.template }.toSet()

            val byTemplate = HashMap<DataTypeTemplate, DataType>()
            for (dataType in DataType.findWhere(DataType.template.isNotNull())) {
                val template = dataType.template
                if (template != null && template in known) {
                    byTemplate[template] = dataType
                }
            }
            for (dataType in DataType.findWhere(DataType.id inList listed)) {
                require(dataType.template in known) {
                    "Stage '${stage.name}' lists data type '${dataType.name}', which ${model.displayName} cannot find."
                }
            }

            val labels = mutableListOf<StageModelLabel>()
            for (label in model.labels) {
                val dataType = byTemplate[label.template]
                    ?: continue
                if (listed.isEmpty() || dataType.id in listed) {
                    labels += StageModelLabel(label.label, dataType.id, label.template.name, label.shape)
                }
            }
            require(labels.isNotEmpty()) {
                "Stage '${stage.name}' has nothing to look for: no data type ${model.displayName} knows is installed."
            }
            return StageModel(
                key = model.key,
                candidateThreshold = model.candidateThreshold,
                isPrompted = model.isPrompted,
                manifestDigest = ModelWorkerFiles.manifestDigest(),
                labels = labels,
            )
        }
    }
}
