package org.tekfive.chalk.classification.pipeline

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.eq
import org.tekfive.jfk.Json
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.data.fkey
import org.tekfive.keep.db.db
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

/**
 * A pipeline as it was when published, which never changes afterward. Classification always runs a version, and
 * each classification it produces carries the version's [digest], so the exact recognizers behind a past result
 * can be read back.
 */
class PipelineVersion(
    val pipelineId: UUID,
    /** Counts the pipeline's versions from 1. */
    val number: Int,
    /** The SHA-256 of [definition] in hex. */
    val digest: String,
    /** A [PipelineDefinition] as JSON text. The digest covers these exact characters. */
    val definition: String,
    val publishedAt: Instant,
) : UuidData() {
    /**
     * @throws IllegalStateException if the stored definition no longer matches the digest, which means the row
     * was changed after it was published.
     */
    fun read(): PipelineDefinition {
        check(digestOf(definition) == digest) { "Pipeline version $id does not match its digest." }
        return PipelineDefinition.fromJson(Json.parse(definition).reqObj)
    }

    companion object : UuidDataTable<PipelineVersion>("classification_pipeline_versions") {
        private const val DIGEST_SIZE = 64

        // A pipeline that has versions cannot be deleted: audit entries name those versions by digest.
        val pipelineId = fkey(PipelineVersion::pipelineId, ClassificationPipeline, onDelete = ReferenceOption.RESTRICT)
        val number = column(PipelineVersion::number)
        val digest = column(PipelineVersion::digest, maxSize = DIGEST_SIZE).index()
        val definition = column(PipelineVersion::definition)
        val publishedAt = column(PipelineVersion::publishedAt)

        init {
            uniqueIndex("classification_pipeline_versions_number_ix", pipelineId, number)
        }

        /**
         * Freezes the pipeline as it is now. Returns the latest version unchanged when nothing differs from it.
         *
         * @throws IllegalArgumentException if the pipeline cannot be frozen or a recognizer in it is not usable.
         */
        fun publish(pipeline: ClassificationPipeline, clock: Clock = Clock.systemUTC()): PipelineVersion {
            return db {
                val definition = PipelineDefinition.of(pipeline)
                CompiledPipeline(definition)
                val text = definition.toJsonString()
                val digest = digestOf(text)
                val latest = latest(pipeline.id)
                if (latest != null && latest.digest == digest) {
                    latest
                } else {
                    val number = (latest?.number ?: 0) + 1
                    create(PipelineVersion(pipeline.id, number, digest, text, clock.instant()))
                }
            }
        }

        fun latest(pipelineId: UUID): PipelineVersion? {
            return db { findWhere(PipelineVersion.pipelineId eq pipelineId).maxByOrNull { it.number } }
        }

        /** The version a classification names in its source. The earliest one when a pipeline returned to it. */
        fun findByDigest(digest: String): PipelineVersion? {
            return db { findWhere(PipelineVersion.digest eq digest).minByOrNull { it.publishedAt } }
        }

        private fun digestOf(text: String): String {
            val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return HexFormat.of().formatHex(hash)
        }
    }
}
