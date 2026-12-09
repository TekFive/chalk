package org.tekfive.chalk.classification

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.tekfive.keep.db.DatabaseHandle
import org.tekfive.keep.migration.Migration
import org.tekfive.keep.migration.MigrationRunner

object ClassificationSchema {
    val tables: List<Table> = listOf(
        DataType,
        DataLabel,
        SensitivityLevel,
        SensitivityRule,
        SensitivityRuleDataTypes,
        SensitivityRuleLabels,
        CounterpartyRating,
        PolicyVersions,
    )

    private object InitialTables : Migration {
        override val version = 1L
        override val name = "Create data types, labels, sensitivity levels, rules, and counterparty ratings"

        override fun apply(tx: JdbcTransaction) {
            // Names are CITEXT columns, so "SSN" and "ssn" cannot both be defined.
            tx.exec("CREATE EXTENSION IF NOT EXISTS citext")
            SchemaUtils.create(*tables.toTypedArray())
            PolicyVersion.createRow()
        }
    }

    fun install(handle: DatabaseHandle) {
        MigrationRunner.run(handle, listOf(InitialTables), namespace = "classification")
    }
}
