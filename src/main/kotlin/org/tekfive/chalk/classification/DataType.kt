package org.tekfive.chalk.classification

import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.column

/** What a piece of sensitive data is, such as a Social Security number or a birthdate. */
class DataType(
    var name: String,
    var description: String?,
    /**
     * Whether an investigator can find a value of this type in the audit history by entering it. The audit history
     * then keeps a keyed fingerprint of each value, so mark only identifiers that people search by.
     */
    var searchable: Boolean,
    /**
     * How a value of this type is put in one standard form before it is fingerprinted. It cannot be changed,
     * because fingerprints already stored under another rule would stop matching.
     */
    val normalizationRule: NormalizationRule,
    /**
     * The template this data type was created from, or null for one an administrator defined. A classification
     * pipeline takes the data type's recognizers from its template.
     */
    val template: DataTypeTemplate? = null,
    /**
     * Whether a value of this type may be named as the reference to a subject where data enters. The audit history
     * then keeps the value itself, encrypted, so mark only an ID that means little outside the system it came
     * from, such as a medical record number.
     */
    var subjectReference: Boolean = false,
    /** The broad kind of data this is. A data type made from a template starts with the template's category. */
    var category: DataCategory = DataCategory.OTHER,
    /**
     * An optional icon identifier interpreted by the consuming application's icon library, or null when no icon is
     * set.
     */
    var icon: String? = null,
) : UuidData() {
    companion object : PolicyTable<DataType>("data_types", ClassificationResources.dataType) {
        val name = column(DataType::name, maxSize = NAME_MAX_SIZE, caseInsensitive = true).uniqueIndex()
        val description = column(DataType::description)
        val searchable = column(DataType::searchable)
        val normalizationRule = column(DataType::normalizationRule)
        val template = column(DataType::template).uniqueIndex()
        val subjectReference = column(DataType::subjectReference)
        val category = column(DataType::category)
        val icon = column(DataType::icon, maxSize = ICON_MAX_SIZE)
    }
}

internal const val NAME_MAX_SIZE = 255
internal const val ICON_MAX_SIZE = 128
