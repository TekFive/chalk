package org.tekfive.chalk.classification.pipeline

import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType

/** How a stage looks, and whether it looks for data types or labels. */
enum class StageKind(
    override val id: Int,
    override val displayName: String,
) : DataEnum {
    /** Runs the patterns, deny lists, and field-name rules of the stage's data types. */
    RECOGNIZERS(1, "Recognizers"),

    /** Asks one language model, which finds data such as names that no pattern can describe. */
    MODEL(2, "Model"),

    /** Runs the recognizers of the labels made from templates. It states labels, such as CUI, and no data types. */
    MARKINGS(3, "Markings"),
    ;

    companion object : DataEnumColumnType<StageKind>()
}
