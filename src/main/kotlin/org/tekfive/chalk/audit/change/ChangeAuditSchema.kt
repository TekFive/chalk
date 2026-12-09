package org.tekfive.chalk.audit.change

import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.tekfive.keep.db.DatabaseHandle
import org.tekfive.keep.migration.Migration
import org.tekfive.keep.migration.MigrationRunner

object ChangeAuditSchema {
    private object InitialTables : Migration {
        override val version = 1L
        override val name = "Create change audit markers"

        override fun apply(tx: JdbcTransaction) {
            SchemaUtils.create(ChangeMarkers)
        }
    }

    fun install(handle: DatabaseHandle) {
        MigrationRunner.run(handle, listOf(InitialTables), namespace = "change_audit")
    }
}
