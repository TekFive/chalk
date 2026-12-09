package org.tekfive.chalk.anonymization

import org.tekfive.chalk.classification.DataType
import java.util.UUID

/** One call to an anonymizer: the mapping it fills, if any, and a count of what it replaced. */
internal class Call(val mapping: AnonymizationMapping?) {
    private val replacements = LinkedHashMap<UUID, Int>()

    /** How many values were replaced, by the data type whose treatment was applied. */
    val replacementsByDataType: Map<UUID, Int>
        get() = replacements

    fun count(dataTypeId: UUID?) {
        if (dataTypeId != null) {
            replacements[dataTypeId] = (replacements[dataTypeId] ?: 0) + 1
        }
    }
}

/** Applies a method to one value. Every replacement goes through here, so each is counted and mapped. */
internal class Replacer(
    private val dataTypesById: Map<UUID, DataType>,
    private val key: AnonymizationKey?,
    private val source: SyntheticValueSource?,
) {
    fun dataTypeOf(dataTypeId: UUID): DataType? {
        return dataTypesById[dataTypeId]
    }

    /** Returns what [original] becomes, or null when it is taken out. */
    fun replace(
        method: AnonymizationMethod,
        dataTypeId: UUID?,
        original: String,
        type: ValueType,
        call: Call,
        scope: String?,
        isDayFirst: Boolean? = null,
    ): String? {
        val dataType = dataTypesById[dataTypeId]
        val context = MethodContext(dataTypeId, dataType, type, key, scope, source, call.mapping, isDayFirst)
        val replaced = method.replace(original, context)
        call.count(dataTypeId)

        val mapping = call.mapping
        if (replaced != null && mapping != null && method.isRestorable) {
            mapping.add(replaced, original, context.standardFormOf(original), dataTypeId)
        }
        return replaced
    }
}
