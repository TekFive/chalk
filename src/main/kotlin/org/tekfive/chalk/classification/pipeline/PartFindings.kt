package org.tekfive.chalk.classification.pipeline

import org.tekfive.jfk.FromJsonObject
import org.tekfive.jfk.ToJsonObject
import java.util.UUID

/** A data type found at one place in a part. Positions count from the start of the part's text. */
internal class FoundPlace(
    val dataTypeId: UUID,
    val detector: String,
    val score: Double,
    val start: Int,
    val end: Int,
    /**
     * Where the value itself begins and ends, when a pattern matched the place. It is narrower than the place
     * when the pattern also read words before the value, such as `MRN:`. Null for a model's answer, which can
     * take in words around the value.
     */
    val valueStart: Int? = null,
    val valueEnd: Int? = null,
) : ToJsonObject {
    /** True when nothing but blank space lies outside the value in [text], the text of the part it was found in. */
    fun isAllOf(text: String): Boolean {
        val from = valueStart ?: start
        val to = valueEnd ?: end
        val firstFilled = text.indexOfFirst { !it.isWhitespace() }
        val lastFilled = text.indexOfLast { !it.isWhitespace() }
        return from <= firstFilled && to > lastFilled
    }

    companion object : FromJsonObject<FoundPlace>
}

/** A data type the part's field name says its whole value is. */
internal class FoundName(
    val dataTypeId: UUID,
    val detector: String,
    val score: Double,
) : ToJsonObject {
    companion object : FromJsonObject<FoundName>
}

/**
 * A label's marking found at one place in a part. [isStated] is false for a match that scored under its stage's
 * threshold, such as a banner line in body text, and for a legend inside quotation marks: it is reported and does
 * not state the label.
 */
internal class FoundMarking(
    val labelId: UUID,
    val recognizer: String,
    val pattern: String,
    val score: Double,
    val isStated: Boolean,
    val start: Int,
    val end: Int,
    val categories: Set<String>,
    val controls: Set<String>,
) : ToJsonObject {
    companion object : FromJsonObject<FoundMarking>
}

/** What the stages found in one part. It holds positions and words of the marking vocabulary, never text. */
internal class PartFindings {
    val places = mutableListOf<FoundPlace>()
    val names = mutableListOf<FoundName>()
    val markings = mutableListOf<FoundMarking>()

    /** Why a stage could not examine all of the part. Empty when every stage did. */
    val gaps = LinkedHashSet<GapReason>()

    fun stored(): StoredFindings {
        return StoredFindings(places.toList(), names.toList(), markings.toList())
    }

    fun restore(stored: StoredFindings) {
        places += stored.places
        names += stored.names
        markings += stored.markings
    }
}

/** The findings of one fully examined part, as a cache keeps them. */
internal class StoredFindings(
    val places: List<FoundPlace>,
    val names: List<FoundName>,
    val markings: List<FoundMarking>,
) : ToJsonObject {
    companion object : FromJsonObject<StoredFindings>
}
