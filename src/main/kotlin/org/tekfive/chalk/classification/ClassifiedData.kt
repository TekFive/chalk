package org.tekfive.chalk.classification

import java.util.UUID

/**
 * One statement that the value at [path] is of a data type. A path names a place in the data, such as
 * `patient.ssn`.
 */
data class FieldClassification(
    val path: String,
    val dataTypeId: UUID,
    val source: ClassificationSource,
)

/** One statement that a label applies to the data as a whole. */
data class LabelClassification(
    val labelId: UUID,
    val source: ClassificationSource,
)

/**
 * What is known about a piece of data: which data types its values are, which labels it carries, and where each
 * of those statements came from. It holds no values.
 *
 * The same data type can be stated for one path by a person and by a classifier. Both statements are kept, so the
 * record shows who agreed.
 */
class ClassifiedData(
    val fields: List<FieldClassification>,
    val labels: List<LabelClassification> = emptyList(),
    /**
     * False when part of the data could not be examined, for example because a classifier stage did not run. Data
     * types may then be missing, so the data is handled at the strictest level.
     */
    val isComplete: Boolean = true,
) {
    val paths: Set<String>
        get() = fields.map { it.path }.toSet()

    val dataTypeIds: Set<UUID>
        get() = fields.map { it.dataTypeId }.toSet()

    val labelIds: Set<UUID>
        get() = labels.map { it.labelId }.toSet()

    fun dataTypeIdsAt(path: String): Set<UUID> {
        return fields.filter { it.path == path }.map { it.dataTypeId }.toSet()
    }

    /**
     * Combines two classifications of the same data. Statements are only ever added: a classifier cannot remove a
     * data type a person stated, and a person cannot remove one a classifier found.
     */
    fun merge(other: ClassifiedData): ClassifiedData {
        return ClassifiedData(
            fields = (fields + other.fields).distinct(),
            labels = (labels + other.labels).distinct(),
            isComplete = isComplete && other.isComplete,
        )
    }

    /** The classification of the given paths only, for an operation that touches part of the data. */
    fun only(paths: Set<String>): ClassifiedData {
        return ClassifiedData(fields.filter { it.path in paths }, labels, isComplete)
    }

    /** The level and matching filter leaves for the data as a whole. */
    fun evaluate(policy: SensitivityPolicy): SensitivityDecision {
        if (!isComplete) {
            return SensitivityDecision(
                level = policy.strictest,
                matchedLeaves = emptyList(),
                usedFallback = true,
            )
        }
        return policy.evaluate(dataTypeIds, labelIds)
    }

    /** The level the data as a whole must be handled at. */
    fun level(policy: SensitivityPolicy): SensitivityLevel {
        return evaluate(policy).level
    }
}
