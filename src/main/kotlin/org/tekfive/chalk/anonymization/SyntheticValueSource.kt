package org.tekfive.chalk.anonymization

import org.tekfive.chalk.classification.DataCategory
import org.tekfive.chalk.classification.DataTypeTemplate
import java.util.UUID

/** How the letters of a value are cased. */
enum class LetterCase {
    UPPER,
    LOWER,

    /** Each word begins with a capital, as `Imani Okafor` does. */
    TITLE,
    MIXED,

    /** The value has no letters. */
    NONE,
}

/** What an original looked like, without anything it said, so a made-up value can look the same. */
class ValueShape(
    val length: Int,
    val words: Int,
    val letterCase: LetterCase,
    /** The original with every letter turned to `a` and every digit to `9`, such as `999-99-9999`. */
    val pattern: String,
)

/** A request for one made-up value. It describes the original and holds none of it. */
class SyntheticRequest(
    val dataTypeId: UUID,
    /** The name the data type has in the application. Null for a data type the anonymizer was not given. */
    val dataTypeName: String?,
    /** The template the data type was made from, when it was made from one. */
    val template: DataTypeTemplate?,
    val category: DataCategory?,
    /**
     * A number derived from the key and the original. The same original gives the same seed in every call, so a
     * source that chooses by the seed gives one person the same made-up name everywhere.
     */
    val seed: Long,
    /** Zero at first, and one more each time a value was turned down. The seed is different for each attempt. */
    val attempt: Int,
    val shape: ValueShape,
    /** What the value must still be. A source answers a [ValueType.NUMBER] request with digits only. */
    val type: ValueType,
)

/**
 * Supplies made-up values that read like real ones, such as names. An application that wants them passes a source
 * to the anonymizer. The library ships no list of names and adds no dependency for them.
 *
 * A source never sees an original. It is given the data type, a seed, and the original's shape, and returns a
 * value or null for a data type it does not make values for. The anonymizer turns down a value that is blank,
 * equal to the original, not valid for the type asked, or already standing for another original, and asks again
 * with the next attempt. When no value is accepted the original gets a pseudonym.
 *
 * A value that reads like a real one can belong to a real person by chance. That is accepted for a name and not
 * for an identifier, so a source should leave identifiers such as Social Security numbers to the library, which
 * makes them from ranges that are never issued.
 */
fun interface SyntheticValueSource {
    fun generate(request: SyntheticRequest): String?
}
