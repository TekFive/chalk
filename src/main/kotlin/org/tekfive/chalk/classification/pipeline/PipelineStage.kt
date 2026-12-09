package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.model.ClassificationModel
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataJoinTable
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.data.fkey
import org.tekfive.keep.db.db
import java.util.UUID

/**
 * One step of a pipeline. Its [kind] says how it looks: with the recognizers of data types, by asking a language
 * model, or with the recognizers of labels. Either way a match counts when its score reaches [scoreThreshold].
 */
class PipelineStage(
    val pipelineId: UUID,
    /** Orders the stages of a pipeline, lowest first. */
    var position: Int,
    var name: String,
    /** From 0 to 1. A match scoring lower is discarded. */
    var scoreThreshold: Double,
    val kind: StageKind = StageKind.RECOGNIZERS,
    /** The model a [StageKind.MODEL] stage asks. Null for every other kind. */
    val model: ClassificationModel? = null,
) : UuidData() {
    companion object : UuidDataTable<PipelineStage>("classification_pipeline_stages") {
        private const val NAME_MAX_SIZE = 255

        val pipelineId = fkey(PipelineStage::pipelineId, ClassificationPipeline, onDelete = ReferenceOption.CASCADE)
        val position = column(PipelineStage::position)
        val name = column(PipelineStage::name, maxSize = NAME_MAX_SIZE)
        val scoreThreshold = column(PipelineStage::scoreThreshold)
        val kind = column(PipelineStage::kind)
        val model = column(PipelineStage::model)

        init {
            uniqueIndex("classification_pipeline_stages_position_ix", pipelineId, position)
            check("classification_pipeline_stages_score_threshold_check") {
                (scoreThreshold greaterEq 0.0) and (scoreThreshold lessEq 1.0)
            }
            check("classification_pipeline_stages_model_check") {
                ((kind eq StageKind.MODEL) and model.isNotNull()) or ((kind neq StageKind.MODEL) and model.isNull())
            }
        }

        /**
         * Stores a stage with the data types it looks for. With no [dataTypeIds] the stage looks for every data
         * type it can: each one created from a template, or for a model stage each one the model knows.
         *
         * @throws IllegalArgumentException if a model stage names no model, another kind of stage names one,
         * or a markings stage lists data types.
         */
        fun define(stage: PipelineStage, dataTypeIds: Set<UUID> = emptySet()): PipelineStage {
            require((stage.kind == StageKind.MODEL) == (stage.model != null)) {
                "A model stage names its model, and no other kind of stage does."
            }
            require(stage.kind != StageKind.MARKINGS || dataTypeIds.isEmpty()) {
                "A markings stage looks for labels and lists no data types."
            }
            return db {
                val created = create(stage)
                for (dataTypeId in dataTypeIds) {
                    PipelineStageDataTypes.insert {
                        it[aId] = created.id
                        it[bId] = dataTypeId
                    }
                }
                created
            }
        }

        fun remove(stage: PipelineStage) {
            db {
                PipelineStageDataTypes.deleteWhere { aId eq stage.id }
                delete(stage)
            }
        }

        fun findByPipeline(pipelineId: UUID): List<PipelineStage> {
            return db { findWhere(PipelineStage.pipelineId eq pipelineId).sortedBy { it.position } }
        }

        /** The data types the stage lists. Empty means every data type the stage can look for. */
        fun dataTypeIds(stageId: UUID): Set<UUID> {
            return db {
                val ids = mutableSetOf<UUID>()
                for (row in PipelineStageDataTypes.selectAll().where { PipelineStageDataTypes.aId eq stageId }) {
                    ids += row[PipelineStageDataTypes.bId]
                }
                ids
            }
        }
    }
}

// The foreign key stops a data type from being deleted while a stage lists it. A stage whose last listed data
// type vanished would otherwise start looking for every data type.
object PipelineStageDataTypes : UuidDataJoinTable<PipelineStage, DataType>(
    name = "classification_pipeline_stage_data_types",
    tableA = PipelineStage,
    tableB = DataType,
    columnAName = "stage_id",
    columnBName = "data_type_id",
)
