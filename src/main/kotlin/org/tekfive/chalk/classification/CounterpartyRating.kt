package org.tekfive.chalk.classification

import org.tekfive.chalk.resource.ResourceRef
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.column
import org.tekfive.keep.data.fkey
import org.tekfive.keep.db.db
import java.util.UUID

/**
 * The strictest sensitivity level a counterparty may receive. A counterparty is anything data is sent to, such as
 * a partner system or a language model, and one with no rating may receive nothing.
 */
class CounterpartyRating(
    val counterpartyTypeId: UUID,
    val counterpartyId: String,
    var levelId: UUID,
) : UuidData() {
    val counterparty: ResourceRef
        get() = ResourceRef(counterpartyTypeId, counterpartyId)

    companion object : PolicyTable<CounterpartyRating>(
        "counterparty_ratings",
        ClassificationResources.counterpartyRating,
    ) {
        private const val ID_MAX_SIZE = 255

        val counterpartyTypeId = column(CounterpartyRating::counterpartyTypeId)
        val counterpartyId = column(CounterpartyRating::counterpartyId, maxSize = ID_MAX_SIZE)
        val levelId = fkey(CounterpartyRating::levelId, SensitivityLevel, onDelete = ReferenceOption.RESTRICT)

        init {
            uniqueIndex("counterparty_ratings_counterparty_ix", counterpartyTypeId, counterpartyId)
        }

        // The history is kept under the counterparty, so a rating removed and given again reads as one history.
        override fun resourceId(data: CounterpartyRating): String {
            return historyId(data.counterpartyTypeId, data.counterpartyId)
        }

        /** The resource a counterparty's rating history is kept under, whether or not it has a rating now. */
        fun resourceOf(counterparty: ResourceRef): ResourceRef {
            return resourceType.ref(historyId(counterparty.typeId, counterparty.id))
        }

        fun findFor(counterparty: ResourceRef): CounterpartyRating? {
            return db {
                findWhere(
                    (counterpartyTypeId eq counterparty.typeId) and (counterpartyId eq counterparty.id),
                ).firstOrNull()
            }
        }

        private fun historyId(typeId: UUID, id: String): String {
            return "$typeId:$id"
        }
    }
}
