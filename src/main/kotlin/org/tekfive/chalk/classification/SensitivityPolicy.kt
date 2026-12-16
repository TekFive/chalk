package org.tekfive.chalk.classification

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.keep.db.db
import java.util.UUID

/**
 * The outcome of evaluating a [SensitivityPolicy] against a piece of data.
 *
 * [matchedLeaves] lists the leaf filters of [level] that matched, or is empty when [usedFallback] is true.
 */
data class SensitivityDecision(
    val level: SensitivityLevel,
    val matchedLeaves: List<SensitivityFilter>,
    /** True when no level filter matched (or classification was incomplete) and the fallback or strictest level was used. */
    val usedFallback: Boolean,
)

/**
 * The sensitivity levels and their filters as they stood when read, used to decide which level applies to data.
 * It does not see later changes; load a new one after the definitions change.
 */
class SensitivityPolicy(
    levels: List<SensitivityLevel>,
    private val dataTypeCategories: Map<UUID, DataCategory> = emptyMap(),
    /** The policy version these definitions were read at. */
    val version: Long = 0,
    ratings: List<CounterpartyRating> = emptyList(),
) {
    private val levelsById = levels.associateBy { it.id }
    private val levelsByRankDesc = levels.sortedByDescending { it.rank }
    private val ratedLevelIds = ratings.associate { it.counterparty to it.levelId }
    private val fallbackLevel = levels.firstOrNull { it.fallback }
    private val strictestLevel = levelsByRankDesc.firstOrNull()

    /**
     * The level with the highest rank, used for data whose classification is not known.
     *
     * @throws IllegalStateException if no sensitivity level is defined.
     */
    val strictest: SensitivityLevel
        get() = checkNotNull(strictestLevel) { "No sensitivity level is defined." }

    /**
     * Evaluates the policy against [dataTypeIds] and [labelIds], returning the strictest matching level and its
     * matched leaf filters. Falls back to the fallback level, or to [strictest] when no fallback is chosen.
     *
     * @throws IllegalStateException if no sensitivity level is defined.
     */
    fun evaluate(dataTypeIds: Set<UUID>, labelIds: Set<UUID>): SensitivityDecision {
        for (level in levelsByRankDesc) {
            val filter = level.filter ?:
                continue
            val matched = filter.matchedLeaves(dataTypeIds, labelIds, dataTypeCategories)
            if (matched.isNotEmpty()) {
                return SensitivityDecision(level = level, matchedLeaves = matched, usedFallback = false)
            }
        }

        if (fallbackLevel != null) {
            return SensitivityDecision(level = fallbackLevel, matchedLeaves = emptyList(), usedFallback = true)
        }

        // With no fallback chosen, unmatched data gets the strictest handling instead of the weakest.
        val strictest = checkNotNull(strictestLevel) { "No sensitivity level is defined." }
        return SensitivityDecision(level = strictest, matchedLeaves = emptyList(), usedFallback = true)
    }

    /**
     * Returns the strictest level whose filter [dataTypeIds] and [labelIds] satisfy.
     *
     * @throws IllegalStateException if no sensitivity level is defined.
     */
    fun levelFor(dataTypeIds: Set<UUID>, labelIds: Set<UUID>): SensitivityLevel {
        return evaluate(dataTypeIds, labelIds).level
    }

    /**
     * Whether [counterparty] may be sent data at [level]: its rating must be at least as strict. A counterparty
     * with no rating may be sent nothing.
     */
    fun mayReceive(counterparty: ResourceRef, level: SensitivityLevel): Boolean {
        val ratedLevelId = ratedLevelIds[counterparty] ?:
            return false
        val rated = levelsById[ratedLevelId]
        checkNotNull(rated) { "A counterparty rating refers to unknown level $ratedLevelId." }
        return level.rank <= rated.rank
    }

    fun isRated(counterparty: ResourceRef): Boolean {
        return counterparty in ratedLevelIds
    }

    companion object {
        fun load(): SensitivityPolicy {
            return db {
                // Read first: it holds off policy changes, so everything read after it belongs to this version.
                val version = PolicyVersion.current()
                val levels = SensitivityLevel.findAll()
                val dataTypeCategories = DataType.findAll().associate { it.id to it.category }
                val ratings = CounterpartyRating.findAll()
                SensitivityPolicy(
                    levels = levels,
                    dataTypeCategories = dataTypeCategories,
                    version = version,
                    ratings = ratings,
                )
            }
        }
    }
}
