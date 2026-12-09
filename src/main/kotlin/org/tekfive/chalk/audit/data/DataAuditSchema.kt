package org.tekfive.chalk.audit.data

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.tekfive.keep.db.DatabaseHandle
import org.tekfive.keep.migration.Migration
import org.tekfive.keep.migration.MigrationRunner

/** Creates the tables that track records. The classification tables must exist first. */
object DataAuditSchema {
    val tables: List<Table> = listOf(
        DataRecord,
        DataRecordField,
        DataRecordLabels,
        DataFingerprints,
        RemovedValues,
        SubjectDictionary,
        SubjectValues,
        RecordSubjects,
        DataEntrySubjects,
        DataLineage,
        RecordLinks,
        DataStepInput,
        DataDisclosures,
    )

    private object InitialTables : Migration {
        override val version = 1L
        override val name = "Create data audit tracking tables"

        override fun apply(tx: JdbcTransaction) {
            SchemaUtils.create(*tables.toTypedArray())
        }
    }

    fun install(handle: DatabaseHandle) {
        MigrationRunner.run(handle, listOf(InitialTables), namespace = "data_audit")
    }
}
