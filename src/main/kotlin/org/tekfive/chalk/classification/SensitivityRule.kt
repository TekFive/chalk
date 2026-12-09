package org.tekfive.chalk.classification

import org.tekfive.chalk.resource.ResourceRef
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataJoinTable
import org.tekfive.keep.data.fkey
import org.tekfive.keep.db.db
import java.util.UUID

/**
 * One combination of data types and labels that puts data at a sensitivity level. A rule matches data that has
 * every data type and every label the rule lists.
 *
 * A rule's lists never change after [define]. Replace a rule by removing it and defining another.
 */
class SensitivityRule(
    val levelId: UUID,
) : UuidData() {
    companion object : PolicyTable<SensitivityRule>("sensitivity_rules", ClassificationResources.sensitivityRule) {
        val levelId = fkey(SensitivityRule::levelId, SensitivityLevel, onDelete = ReferenceOption.RESTRICT)

        /**
         * Stores a rule for [levelId] with its data types and labels in one transaction. The rule's audit entry
         * holds both lists.
         *
         * @throws IllegalArgumentException if both lists are empty.
         */
        fun define(levelId: UUID, dataTypeIds: Set<UUID>, labelIds: Set<UUID>, actor: ResourceRef): SensitivityRule {
            // A rule that lists nothing would match all data and override the fallback level.
            require(dataTypeIds.isNotEmpty() || labelIds.isNotEmpty()) {
                "A sensitivity rule needs at least one data type or label."
            }

            return db {
                val rule = create(SensitivityRule(levelId), actor, terms(dataTypeIds, labelIds))
                for (dataTypeId in dataTypeIds) {
                    SensitivityRuleDataTypes.insert {
                        it[aId] = rule.id
                        it[bId] = dataTypeId
                    }
                }
                for (labelId in labelIds) {
                    SensitivityRuleLabels.insert {
                        it[aId] = rule.id
                        it[bId] = labelId
                    }
                }
                rule
            }
        }

        fun remove(rule: SensitivityRule, actor: ResourceRef) {
            db {
                val dataTypeIds = mutableSetOf<UUID>()
                for (row in SensitivityRuleDataTypes.selectAll().where { SensitivityRuleDataTypes.aId eq rule.id }) {
                    dataTypeIds.add(row[SensitivityRuleDataTypes.bId])
                }
                val labelIds = mutableSetOf<UUID>()
                for (row in SensitivityRuleLabels.selectAll().where { SensitivityRuleLabels.aId eq rule.id }) {
                    labelIds.add(row[SensitivityRuleLabels.bId])
                }

                SensitivityRuleDataTypes.deleteWhere { aId eq rule.id }
                SensitivityRuleLabels.deleteWhere { aId eq rule.id }
                delete(rule, actor, terms(dataTypeIds, labelIds))
            }
        }

        private fun terms(dataTypeIds: Set<UUID>, labelIds: Set<UUID>): Map<String, Any?> {
            return mapOf(
                "dataTypeIds" to dataTypeIds.map { it.toString() }.sorted(),
                "labelIds" to labelIds.map { it.toString() }.sorted(),
            )
        }

        /** Reads every rule with its data types and labels. Uses three queries whatever the number of rules. */
        fun findAllTerms(): List<SensitivityRuleTerms> {
            return db {
                val dataTypeIds = mutableMapOf<UUID, MutableSet<UUID>>()
                for (row in SensitivityRuleDataTypes.selectAll()) {
                    val ruleId = row[SensitivityRuleDataTypes.aId]
                    dataTypeIds.getOrPut(ruleId) { mutableSetOf() }.add(row[SensitivityRuleDataTypes.bId])
                }

                val labelIds = mutableMapOf<UUID, MutableSet<UUID>>()
                for (row in SensitivityRuleLabels.selectAll()) {
                    val ruleId = row[SensitivityRuleLabels.aId]
                    labelIds.getOrPut(ruleId) { mutableSetOf() }.add(row[SensitivityRuleLabels.bId])
                }

                val terms = mutableListOf<SensitivityRuleTerms>()
                for (rule in findAll()) {
                    val ruleDataTypeIds = dataTypeIds[rule.id] ?: emptySet()
                    val ruleLabelIds = labelIds[rule.id] ?: emptySet()
                    terms.add(SensitivityRuleTerms(rule.levelId, ruleDataTypeIds, ruleLabelIds))
                }
                terms
            }
        }
    }
}

/** The data types and labels one rule requires, and the level it leads to. */
data class SensitivityRuleTerms(
    val levelId: UUID,
    val dataTypeIds: Set<UUID>,
    val labelIds: Set<UUID>,
)

// The foreign keys stop a data type or label from being deleted while a rule requires it. Without them the rule
// could never match again, and data would silently fall to a less strict level.
object SensitivityRuleDataTypes : UuidDataJoinTable<SensitivityRule, DataType>(
    name = "sensitivity_rule_data_types",
    tableA = SensitivityRule,
    tableB = DataType,
    columnAName = "rule_id",
    columnBName = "data_type_id",
)

object SensitivityRuleLabels : UuidDataJoinTable<SensitivityRule, DataLabel>(
    name = "sensitivity_rule_labels",
    tableA = SensitivityRule,
    tableB = DataLabel,
    columnAName = "rule_id",
    columnBName = "label_id",
)
