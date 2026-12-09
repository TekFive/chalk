package org.tekfive.chalk.audit.event

import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.tekfive.keep.db.DatabaseHandle
import org.tekfive.keep.migration.Migration
import org.tekfive.keep.migration.MigrationRunner

/** Creates the tables of the events audit. */
object EventAuditSchema {
    private object InitialTables : Migration {
        override val version = 1L
        override val name = "Create events audit tables"

        override fun apply(tx: JdbcTransaction) {
            SchemaUtils.create(EventKindSetting, EventAttributeFingerprints)
        }
    }

    fun install(handle: DatabaseHandle) {
        MigrationRunner.run(handle, listOf(InitialTables), namespace = "event_audit")
    }
}
