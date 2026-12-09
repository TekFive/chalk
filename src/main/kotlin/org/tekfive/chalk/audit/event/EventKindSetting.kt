package org.tekfive.chalk.audit.event

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.audit.change.AuditedTable
import org.jetbrains.exposed.v1.core.eq
import org.tekfive.ack.Ack
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.column
import org.tekfive.keep.db.db
import java.util.UUID

/**
 * How one event kind is handled: how long its entries are kept, and whether it is recorded. [retentionDays] of
 * null keeps the entries for good. Every change is recorded on the change chain under the kind's ID.
 */
class EventKindSetting(
    val kindId: UUID,
    var name: String,
    var retentionDays: Int?,
    var enabled: Boolean,
) : UuidData() {
    companion object : AuditedTable<EventKindSetting>("event_kind_settings", EventResources.eventKind) {
        val kindId = column(EventKindSetting::kindId).uniqueIndex()
        val name = column(EventKindSetting::name, maxSize = NAME_MAX_SIZE)
        val retentionDays = column(EventKindSetting::retentionDays)
        val enabled = column(EventKindSetting::enabled)

        private const val NAME_MAX_SIZE = 255

        private val defaultRetentionDays = Ack.int(
            "EVENT_AUDIT_DEFAULT_RETENTION_DAYS",
            2190,
            min = 1,
            description = "Days the entries of an event kind are kept until an administrator sets another period.",
        )

        override fun resourceId(data: EventKindSetting): String {
            return data.kindId.toString()
        }

        /** The retention a kind starts with: the configured default, or the kind's minimum when that is longer. */
        internal fun initialRetentionDays(kind: EventKind): Int {
            return maxOf(defaultRetentionDays(), kind.minimumRetentionDays)
        }

        fun findByKind(kind: EventKind): EventKindSetting? {
            return db { findWhere(kindId eq kind.id).firstOrNull() }
        }

        /**
         * Creates the setting of each kind in [kinds] that has none. A setting that exists is left as it is, so an
         * administrator's changes survive.
         */
        fun install(kinds: List<EventKind>, actor: ResourceRef): List<EventKindSetting> {
            return db {
                val settings = mutableListOf<EventKindSetting>()
                for (kind in kinds) {
                    val existing = findByKind(kind)
                    if (existing != null) {
                        settings.add(existing)
                        continue
                    }
                    val created = EventKindSetting(kind.id, kind.name, initialRetentionDays(kind), enabled = true)
                    settings.add(create(created, actor))
                }
                settings
            }
        }

        /**
         * Changes how [kind] is handled. Entries already written keep the retention they were written with.
         *
         * @throws IllegalArgumentException when [retentionDays] is below the kind's minimum, or [enabled] is false
         * for a kind that is always recorded.
         */
        fun change(kind: EventKind, retentionDays: Int?, enabled: Boolean, actor: ResourceRef): EventKindSetting {
            require(retentionDays == null || retentionDays >= 1) { "Retention must be at least one day." }
            require(retentionDays == null || retentionDays >= kind.minimumRetentionDays) {
                "Retention is below the minimum of ${kind.minimumRetentionDays} days for this event kind."
            }
            require(enabled || !kind.isAlwaysRecorded) { "This event kind cannot be turned off." }

            return db {
                val existing = findByKind(kind)
                val setting = checkNotNull(existing) { "Event kind ${kind.key} has no setting. Install it first." }
                setting.retentionDays = retentionDays
                setting.enabled = enabled
                update(setting, actor)
            }
        }
    }
}

/**
 * The settings of every event kind as they stood when read. The limits a kind declares in code win over its
 * setting, so a row changed by a statement run directly against the database cannot turn off a kind that must be
 * recorded or shorten its retention below the minimum.
 */
class EventHandling(settings: List<EventKindSetting>) {
    private val settingsByKindId = settings.associateBy { it.kindId }

    /** A kind with no setting is recorded: losing events is the worse mistake. */
    fun isRecorded(kind: EventKind): Boolean {
        if (kind.isAlwaysRecorded) {
            return true
        }
        val setting = settingsByKindId[kind.id] ?:
            return true
        return setting.enabled
    }

    /** The days an entry of [kind] written now is kept, or null when it is kept for good. */
    fun retentionDays(kind: EventKind): Int? {
        val setting = settingsByKindId[kind.id] ?:
            return EventKindSetting.initialRetentionDays(kind)
        val days = setting.retentionDays ?:
            return null
        return maxOf(days, kind.minimumRetentionDays)
    }

    companion object {
        /** Reads every setting. Call it inside a transaction. */
        fun load(): EventHandling {
            return EventHandling(EventKindSetting.findAll())
        }
    }
}
