package org.tekfive.chalk.classification

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.regexp
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.column
import org.tekfive.keep.data.fkey
import org.tekfive.keep.db.db
import java.time.Duration
import java.time.Instant
import java.util.UUID

private const val COLOR_SIZE = 7
private const val COLOR_PATTERN = "^#[0-9A-Fa-f]{6}$"

/** How carefully data must be handled. The deploying organization defines its own levels. */
class SensitivityLevel(
    var name: String,
    var description: String?,
    /** Orders the levels. A higher rank is stricter, and the strictest matching level applies to data. */
    var rank: Int,
    var failureMode: AuditFailureMode,
    /** The least time audit history for data at this level is kept. Null keeps it indefinitely. */
    var retentionDays: Int?,
    /** Marks the one level that applies to data no filter matches. */
    var fallback: Boolean,
    /** Shown behind the level's name in a light theme, as `#RRGGBB`. */
    var backgroundColorLight: String,
    /** Shown behind the level's name in a dark theme, as `#RRGGBB`. */
    var backgroundColorDark: String,
    /**
     * The longest data at this level may be kept while it is only passing through, such as between the steps of a
     * workflow run. Null sets no limit of its own, and the limit of the store holding the data applies.
     */
    var transientMaxAgeHours: Int? = null,
    /** The monotonic filter that decides when this level applies to data, or null if this level has no filter. */
    var filter: SensitivityFilter? = null,
) : UuidData() {
    /** When data at this level that started passing through at [startedAt] must be gone, if the level says. */
    fun transientDeadline(startedAt: Instant): Instant? {
        val hours = transientMaxAgeHours ?:
            return null

        return startedAt.plus(Duration.ofHours(hours.toLong()))
    }

    companion object : PolicyTable<SensitivityLevel>(
        "sensitivity_levels",
        ClassificationResources.sensitivityLevel,
    ) {
        val name = column(SensitivityLevel::name, maxSize = NAME_MAX_SIZE, caseInsensitive = true).uniqueIndex()
        val description = column(SensitivityLevel::description)
        val rank = column(SensitivityLevel::rank).uniqueIndex()
        val failureMode = column(SensitivityLevel::failureMode)
        val retentionDays = column(SensitivityLevel::retentionDays)
        val fallback = column(SensitivityLevel::fallback)
        val backgroundColorLight = column(SensitivityLevel::backgroundColorLight, maxSize = COLOR_SIZE)
        val backgroundColorDark = column(SensitivityLevel::backgroundColorDark, maxSize = COLOR_SIZE)
        val transientMaxAgeHours = column(SensitivityLevel::transientMaxAgeHours)
        val filter = column(SensitivityLevel::filter, SensitivityFilter)

        init {
            check("sensitivity_levels_background_color_light_check") { backgroundColorLight regexp COLOR_PATTERN }
            check("sensitivity_levels_background_color_dark_check") { backgroundColorDark regexp COLOR_PATTERN }
            check("sensitivity_levels_retention_days_check") { retentionDays greater 0 }
            check("sensitivity_levels_transient_max_age_hours_check") { transientMaxAgeHours greater 0 }
            uniqueIndex("sensitivity_levels_one_fallback_ix", fallback) { fallback eq true }
        }

        override fun create(
            data: SensitivityLevel,
            actor: ResourceRef,
            related: Map<String, Any?>,
        ): SensitivityLevel {
            return db {
                val created = super.create(data, actor, related)
                syncFilterReferences(created.id, created.filter)
                created
            }
        }

        override fun update(data: SensitivityLevel, actor: ResourceRef): SensitivityLevel {
            return db {
                val updated = super.update(data, actor)
                syncFilterReferences(updated.id, updated.filter)
                updated
            }
        }

        override fun delete(
            data: SensitivityLevel,
            actor: ResourceRef,
            related: Map<String, Any?>,
        ) {
            check(data.linkedToDb) { "Cannot delete: data has no id" }
            db {
                SensitivityLevelDataTypes.deleteWhere { levelId eq data.id }
                SensitivityLevelLabels.deleteWhere { levelId eq data.id }
                super.delete(data, actor, related)
            }
        }

        private fun syncFilterReferences(levelId: UUID, filter: SensitivityFilter?) {
            SensitivityLevelDataTypes.deleteWhere { SensitivityLevelDataTypes.levelId eq levelId }
            SensitivityLevelLabels.deleteWhere { SensitivityLevelLabels.levelId eq levelId }
            if (filter == null) {
                return
            }

            for (dataTypeId in filter.referencedDataTypeIds()) {
                SensitivityLevelDataTypes.insert {
                    it[SensitivityLevelDataTypes.levelId] = levelId
                    it[SensitivityLevelDataTypes.dataTypeId] = dataTypeId
                }
            }
            for (labelId in filter.referencedLabelIds()) {
                SensitivityLevelLabels.insert {
                    it[SensitivityLevelLabels.levelId] = levelId
                    it[SensitivityLevelLabels.labelId] = labelId
                }
            }
        }
    }
}

// The foreign keys stop a data type or label from being deleted while a level's filter references it. Without them
// a filter could stop matching and data would silently fall to a less strict level.
object SensitivityLevelDataTypes : Table("sensitivity_level_data_types") {
    val levelId = fkey("level_id", SensitivityLevel, onDelete = ReferenceOption.CASCADE)
    val dataTypeId = fkey("data_type_id", DataType, onDelete = ReferenceOption.RESTRICT)

    override val primaryKey = PrimaryKey(levelId, dataTypeId)
}

object SensitivityLevelLabels : Table("sensitivity_level_labels") {
    val levelId = fkey("level_id", SensitivityLevel, onDelete = ReferenceOption.CASCADE)
    val labelId = fkey("label_id", DataLabel, onDelete = ReferenceOption.RESTRICT)

    override val primaryKey = PrimaryKey(levelId, labelId)
}
