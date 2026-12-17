package org.tekfive.chalk.classification.pipeline

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.lessEq
import org.tekfive.chalk.classification.ICON_MAX_SIZE
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.db.db

/**
 * A named way of classifying data: an ordered list of stages and the settings they share. Editing a pipeline has
 * no effect on classification until a new version is published with [PipelineVersion.publish].
 */
class ClassificationPipeline(
    var name: String,
    var description: String?,
    /** How many words before a match are searched for a data type's context terms. */
    var contextWindow: Int = DEFAULT_CONTEXT_WINDOW,
    /** Added to a match's score when a context term is found. */
    var contextBoost: Double = DEFAULT_CONTEXT_BOOST,
    /** The least score a match has once a context term is found. */
    var contextFloor: Double = DEFAULT_CONTEXT_FLOOR,
    /**
     * An optional icon identifier interpreted by the consuming application's icon library, or null when no icon is
     * set.
     */
    var icon: String? = null,
    /** Marks this pipeline as the default classification pipeline. At most one pipeline may be the default. */
    var defaultPipeline: Boolean = false,
) : UuidData() {
    companion object : UuidDataTable<ClassificationPipeline>("classification_pipelines") {
        const val DEFAULT_CONTEXT_WINDOW = 5
        const val DEFAULT_CONTEXT_BOOST = 0.35
        const val DEFAULT_CONTEXT_FLOOR = 0.4
        private const val NAME_MAX_SIZE = 255

        val name = column(ClassificationPipeline::name, maxSize = NAME_MAX_SIZE, caseInsensitive = true).uniqueIndex()
        val description = column(ClassificationPipeline::description)
        val contextWindow = column(ClassificationPipeline::contextWindow)
        val contextBoost = column(ClassificationPipeline::contextBoost)
        val contextFloor = column(ClassificationPipeline::contextFloor)
        val icon = column(ClassificationPipeline::icon, maxSize = ICON_MAX_SIZE)
        val defaultPipeline = column(ClassificationPipeline::defaultPipeline)

        init {
            check("classification_pipelines_context_window_check") { contextWindow greaterEq 0 }
            check("classification_pipelines_context_boost_check") {
                (contextBoost greaterEq 0.0) and (contextBoost lessEq 1.0)
            }
            check("classification_pipelines_context_floor_check") {
                (contextFloor greaterEq 0.0) and (contextFloor lessEq 1.0)
            }
            uniqueIndex("classification_pipelines_default_ix", defaultPipeline) { defaultPipeline eq true }
        }

        /** The single default classification pipeline, or null when none is marked as default. */
        fun findDefault(): ClassificationPipeline? {
            return db { findWhere(defaultPipeline eq true).singleOrNull() }
        }

        /**
         * Marks [pipeline] as the default classification pipeline, clearing any previously marked default first.
         *
         * @throws IllegalStateException if [pipeline] has not been persisted or no longer exists.
         */
        fun setDefault(pipeline: ClassificationPipeline): ClassificationPipeline {
            return db {
                check(pipeline.linkedToDb) { "Classification pipeline has not been persisted." }
                val stored = checkNotNull(findById(pipeline.id)) {
                    "Classification pipeline ${pipeline.id} does not exist."
                }
                val current = findDefault()
                if (current != null && current.id == stored.id) {
                    stored
                } else {
                    if (current != null) {
                        current.defaultPipeline = false
                        update(current)
                    }
                    stored.defaultPipeline = true
                    update(stored)
                }
            }
        }
    }
}
