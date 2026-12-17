package org.tekfive.chalk.classification.pipeline

import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType

/** Where a pipeline version sits in its lifecycle. */
enum class PipelineVersionStatus(
    override val id: Int,
    override val displayName: String,
) : DataEnum {
    /** Under preparation. Editable and discardable, and cannot be used for classification. */
    DRAFT(1, "Draft"),

    /** The active frozen version of its pipeline. Immutable once published. */
    PUBLISHED(2, "Published"),

    /** A previously published version kept for audit history and historical reproducibility. Immutable. */
    ARCHIVED(3, "Archived"),
    ;

    companion object : DataEnumColumnType<PipelineVersionStatus>()
}
