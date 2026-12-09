package org.tekfive.chalk.anonymization

import org.tekfive.chalk.classification.DataCategory
import org.tekfive.chalk.classification.DataType
import java.util.UUID

/**
 * The methods for one data type. [wholeValue] applies when the data type is all of a value, such as a field named
 * `ssn`. [inText] applies when it is found inside a longer value, such as a number in a sentence.
 *
 * @throws IllegalArgumentException if [inText] is [AnonymizationMethod.Remove], which would cut words out of a
 * sentence and leave no sign that anything was there.
 */
class Treatment(
    val wholeValue: AnonymizationMethod,
    val inText: AnonymizationMethod = wholeValue,
) {
    init {
        require(inText !is AnonymizationMethod.Remove) {
            "Remove applies to a whole value. Name another method for the data type inside text."
        }
    }
}

/** What happens to a part that a stage could not fully examine, where sensitive data may have been missed. */
enum class GapAction {
    /** The call fails and returns nothing. */
    FAIL,

    /** The whole part is replaced with a placeholder, and the rest of the content is anonymized as usual. */
    REDACT_PART,
}

/**
 * Says which data types an anonymizer hides and how. The treatment of a data type is the one [byDataType] names
 * for it, or else the one [byCategory] names for its category, or else [everythingElse].
 *
 * [everythingElse] has no default. A data type the profile does not mention is hidden or kept because the
 * application said so, never by oversight.
 */
class AnonymizationProfile(
    val everythingElse: Treatment,
    /** Treatments by the id of a [DataType]. */
    val byDataType: Map<UUID, Treatment> = emptyMap(),
    val byCategory: Map<DataCategory, Treatment> = emptyMap(),
    val onGap: GapAction = GapAction.FAIL,
) {
    /** Every method the profile can apply. */
    internal val methods: List<AnonymizationMethod>
        get() {
            val all = mutableListOf<AnonymizationMethod>()
            for (treatment in byDataType.values + byCategory.values + everythingElse) {
                all += treatment.wholeValue
                all += treatment.inText
            }
            return all
        }

    /** [dataType] is null for a data type the anonymizer was not given, which gets [everythingElse]. */
    internal fun treatmentOf(dataTypeId: UUID, dataType: DataType?): Treatment {
        val forDataType = byDataType[dataTypeId]
        if (forDataType != null) {
            return forDataType
        }
        if (dataType == null) {
            return everythingElse
        }
        return byCategory[dataType.category] ?: everythingElse
    }
}
