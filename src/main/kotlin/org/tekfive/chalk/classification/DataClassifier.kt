package org.tekfive.chalk.classification

/**
 * Examines values and states which data types they are. A classification pipeline implements this; so can a fixed
 * mapping for a source whose shape is known.
 */
interface DataClassifier {
    /**
     * [values] maps each path in the data to its value as text. A classifier that could not examine everything
     * returns a result with [ClassifiedData.isComplete] false and never throws for that reason.
     */
    fun classify(values: Map<String, String>): ClassifiedData
}
