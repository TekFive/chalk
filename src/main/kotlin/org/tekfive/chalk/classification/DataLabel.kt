package org.tekfive.chalk.classification

import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.column

/** A marking placed on a whole item, such as "this document is CUI", whatever data types the item holds. */
class DataLabel(
    var name: String,
    var description: String?,
    /**
     * The template this label was created from, or null for one an administrator defined. A classification
     * pipeline takes the label's recognizers from its template, so only a person can state a label without one.
     */
    val template: DataLabelTemplate? = null,
) : UuidData() {
    companion object : PolicyTable<DataLabel>("data_labels", ClassificationResources.dataLabel) {
        val name = column(DataLabel::name, maxSize = NAME_MAX_SIZE, caseInsensitive = true).uniqueIndex()
        val description = column(DataLabel::description)
        val template = column(DataLabel::template).uniqueIndex()
    }
}
