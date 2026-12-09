package org.tekfive.chalk.classification.pipeline

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.tekfive.keep.db.DatabaseHandle
import org.tekfive.keep.migration.Migration
import org.tekfive.keep.migration.MigrationRunner

object PipelineSchema {
    val tables: List<Table> = listOf(
        ClassificationPipeline,
        PipelineStage,
        PipelineStageDataTypes,
        PipelineVersion,
        CachedFindings,
    )

    private object InitialTables : Migration {
        override val version = 1L
        override val name = "Create classification pipelines, stages, versions and cached findings"

        override fun apply(tx: JdbcTransaction) {
            SchemaUtils.create(*tables.toTypedArray())
        }
    }

    /** Requires the tables of `ClassificationSchema`, which the stages refer to. */
    fun install(handle: DatabaseHandle) {
        MigrationRunner.run(handle, listOf(InitialTables), namespace = "classification_pipeline")
    }
}
