package org.tekfive.chalk.classification

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.keep.db.db
import java.util.UUID

/**
 * The sensitivity levels and rules as they stood when read, used to decide which level applies to data.
 * It does not see later changes; load a new one after the definitions change.
 */
class SensitivityPolicy(
    levels: List<SensitivityLevel>,
    private val rules: List<SensitivityRuleTerms>,
    /** The policy version these definitions were read at. */
    val version: Long = 0,
    ratings: List<CounterpartyRating> = emptyList(),
) {
    private val levelsById = levels.associateBy { it.id }
    private val ratedLevelIds = ratings.associate { it.counterparty to it.levelId }
    private val fallbackLevel = levels.firstOrNull { it.fallback }
    private val strictestLevel = levels.maxByOrNull { it.rank }

    /**
     * The level with the highest rank, used for data whose classification is not known.
     *
     * @throws IllegalStateException if no sensitivity level is defined.
     */
    val strictest: SensitivityLevel
        get() = checkNotNull(strictestLevel) { "No sensitivity level is defined." }

    /**
     * Returns the strictest level with a rule that [dataTypeIds] and [labelIds] satisfy.
     *
     * @throws IllegalStateException if no sensitivity level is defined.
     */
    fun levelFor(dataTypeIds: Set<UUID>, labelIds: Set<UUID>): SensitivityLevel {
        var matched: SensitivityLevel? = null
        for (rule in rules) {
            if (!dataTypeIds.containsAll(rule.dataTypeIds) || !labelIds.containsAll(rule.labelIds)) {
                continue
            }
            val level = levelsById[rule.levelId]
            checkNotNull(level) { "Sensitivity rule refers to unknown level ${rule.levelId}." }
            if (matched == null || level.rank > matched.rank) {
                matched = level
            }
        }
        if (matched != null) {
            return matched
        }

        if (fallbackLevel != null) {
            return fallbackLevel
        }

        // With no fallback chosen, unmatched data gets the strictest handling instead of the weakest.
        return checkNotNull(strictestLevel) { "No sensitivity level is defined." }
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
                SensitivityPolicy(
                    SensitivityLevel.findAll(),
                    SensitivityRule.findAllTerms(),
                    version,
                    CounterpartyRating.findAll(),
                )
            }
        }
    }
}
