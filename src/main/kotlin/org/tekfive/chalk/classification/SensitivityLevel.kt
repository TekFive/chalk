package org.tekfive.chalk.classification

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.regexp
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.column
import java.time.Duration
import java.time.Instant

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
    /** Marks the one level that applies to data no rule matches. */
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

        init {
            check("sensitivity_levels_background_color_light_check") { backgroundColorLight regexp COLOR_PATTERN }
            check("sensitivity_levels_background_color_dark_check") { backgroundColorDark regexp COLOR_PATTERN }
            check("sensitivity_levels_retention_days_check") { retentionDays greater 0 }
            check("sensitivity_levels_transient_max_age_hours_check") { transientMaxAgeHours greater 0 }
            uniqueIndex("sensitivity_levels_one_fallback_ix", fallback) { fallback eq true }
        }
    }
}
