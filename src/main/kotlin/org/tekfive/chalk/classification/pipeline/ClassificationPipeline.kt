package org.tekfive.chalk.classification.pipeline

import org.jetbrains.exposed.v1.core.eq
import org.tekfive.chalk.classification.ICON_MAX_SIZE
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.db.db

/**
 * A named classification pipeline. The pipeline itself holds only identity and metadata; its context settings and
 * ordered stages live on each [PipelineVersion].
 */
class ClassificationPipeline(
    var name: String,
    var description: String? = null,
    /**
     * An optional icon identifier interpreted by the consuming application's icon library, or null when no icon is
     * set.
     */
    var icon: String? = null,
    /** Marks this pipeline as the default classification pipeline. At most one pipeline may be the default. */
    var defaultPipeline: Boolean = false,
) : UuidData() {
    companion object : UuidDataTable<ClassificationPipeline>("classification_pipelines") {
        private const val NAME_MAX_SIZE = 255

        val name = column(ClassificationPipeline::name, maxSize = NAME_MAX_SIZE, caseInsensitive = true).uniqueIndex()
        val description = column(ClassificationPipeline::description)
        val icon = column(ClassificationPipeline::icon, maxSize = ICON_MAX_SIZE)
        val defaultPipeline = column(ClassificationPipeline::defaultPipeline)

        init {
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
