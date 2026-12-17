package org.tekfive.chalk.classification.pipeline

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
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
 * A version of a pipeline in its lifecycle: [PipelineVersionStatus.DRAFT], [PipelineVersionStatus.PUBLISHED], or
 * [PipelineVersionStatus.ARCHIVED]. Classification always runs a published or archived version, never a draft, and
 * each classification it produces carries the version's [digest], so the exact recognizers behind a past result
 * can be read back.
 */
class PipelineVersion(
    val pipelineId: UUID,
    /** Counts the pipeline's versions from 1. */
    val number: Int,
    /** Where this version sits in its lifecycle. */
    var status: PipelineVersionStatus,
    /** The SHA-256 of [definition] in hex. */
    var digest: String,
    /** A [PipelineDefinition] as JSON text. The digest covers these exact characters. */
    var definition: String,
    var publishedAt: Instant? = null,
    var archivedAt: Instant? = null,
) : UuidData() {
    /**
     * @throws IllegalStateException if the stored definition no longer matches the digest, which means the row
     * was changed outside version management.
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
        val status = column(PipelineVersion::status)
        val digest = column(PipelineVersion::digest, maxSize = DIGEST_SIZE).index()
        val definition = column(PipelineVersion::definition)
        val publishedAt = column(PipelineVersion::publishedAt)
        val archivedAt = column(PipelineVersion::archivedAt)

        init {
            uniqueIndex("classification_pipeline_versions_number_ix", pipelineId, number)
            uniqueIndex("classification_pipeline_versions_one_draft_ix", pipelineId) {
                status eq PipelineVersionStatus.DRAFT
            }
            uniqueIndex("classification_pipeline_versions_one_published_ix", pipelineId) {
                status eq PipelineVersionStatus.PUBLISHED
            }
            check("classification_pipeline_versions_status_timestamps_check") {
                ((status eq PipelineVersionStatus.DRAFT) and publishedAt.isNull() and archivedAt.isNull()) or
                    ((status eq PipelineVersionStatus.PUBLISHED) and publishedAt.isNotNull() and archivedAt.isNull()) or
                    ((status eq PipelineVersionStatus.ARCHIVED) and publishedAt.isNotNull() and archivedAt.isNotNull())
            }
        }

        /** All versions of [pipelineId], newest ([number]) first. */
        fun findByPipeline(pipelineId: UUID): List<PipelineVersion> {
            return db { findWhere(PipelineVersion.pipelineId eq pipelineId).sortedByDescending { it.number } }
        }

        /** The single draft version of [pipelineId], or null when none exists. */
        fun findDraft(pipelineId: UUID): PipelineVersion? {
            return db {
                findWhere(
                    (PipelineVersion.pipelineId eq pipelineId) and (status eq PipelineVersionStatus.DRAFT),
                ).singleOrNull()
            }
        }

        /** The single published version of [pipelineId], or null when none exists. */
        fun findPublished(pipelineId: UUID): PipelineVersion? {
            return db {
                findWhere(
                    (PipelineVersion.pipelineId eq pipelineId) and (status eq PipelineVersionStatus.PUBLISHED),
                ).singleOrNull()
            }
        }

        /** The version with the highest [number] for [pipelineId] across all statuses, or null. */
        fun latest(pipelineId: UUID): PipelineVersion? {
            return db { findWhere(PipelineVersion.pipelineId eq pipelineId).maxByOrNull { it.number } }
        }

        /**
         * The published or archived version a classification names in its source. Never returns a draft. When a
         * pipeline returned to an earlier definition, returns the earliest published version with that digest.
         */
        fun findByDigest(digest: String): PipelineVersion? {
            return db {
                val matches = findWhere(
                    (PipelineVersion.digest eq digest) and (status neq PipelineVersionStatus.DRAFT),
                )
                var earliest: PipelineVersion? = null
                var earliestPublishedAt: Instant? = null
                for (candidate in matches) {
                    val publishedAt = candidate.publishedAt
                        ?: continue
                    if (earliestPublishedAt == null || publishedAt.isBefore(earliestPublishedAt)) {
                        earliest = candidate
                        earliestPublishedAt = publishedAt
                    }
                }
                earliest
            }
        }

        /**
         * Creates a new draft version for [pipeline] holding [definition] (by default frozen from [pipeline]'s
         * current stages). A pipeline may hold at most one draft at a time.
         *
         * @throws IllegalStateException if [pipeline] already has a draft version.
         * @throws IllegalArgumentException if [definition] belongs to a different pipeline.
         */
        fun createDraft(
            pipeline: ClassificationPipeline,
            definition: PipelineDefinition = PipelineDefinition.of(pipeline),
        ): PipelineVersion {
            return db {
                require(definition.pipelineId == pipeline.id) {
                    "Definition pipeline ${definition.pipelineId} does not match pipeline ${pipeline.id}."
                }
                check(findDraft(pipeline.id) == null) {
                    "Pipeline ${pipeline.id} already has a draft version."
                }
                val text = definition.toJsonString()
                val digest = digestOf(text)
                val number = (latest(pipeline.id)?.number ?: 0) + 1
                create(
                    PipelineVersion(
                        pipelineId = pipeline.id,
                        number = number,
                        status = PipelineVersionStatus.DRAFT,
                        digest = digest,
                        definition = text,
                    ),
                )
            }
        }

        /**
         * Replaces the definition of a draft [version] with [definition].
         *
         * @throws IllegalStateException if [version] no longer exists or is not a draft.
         * @throws IllegalArgumentException if [definition] belongs to a different pipeline.
         */
        fun saveDraft(version: PipelineVersion, definition: PipelineDefinition): PipelineVersion {
            return db {
                val stored = requireStored(version)
                check(stored.status == PipelineVersionStatus.DRAFT) {
                    "Only a draft pipeline version can be modified; " +
                        "version ${stored.id} is ${stored.status.displayName}."
                }
                require(definition.pipelineId == stored.pipelineId) {
                    "Definition pipeline ${definition.pipelineId} does not match version pipeline ${stored.pipelineId}."
                }
                val text = definition.toJsonString()
                stored.definition = text
                stored.digest = digestOf(text)
                update(stored)
            }
        }

        /**
         * Replaces the definition of a draft [version] by freezing [pipeline]'s current stages.
         *
         * @throws IllegalStateException if [version] no longer exists or is not a draft.
         * @throws IllegalArgumentException if [pipeline] does not match [version] or cannot be frozen.
         */
        fun saveDraft(version: PipelineVersion, pipeline: ClassificationPipeline): PipelineVersion {
            return db {
                val stored = requireStored(version)
                check(stored.status == PipelineVersionStatus.DRAFT) {
                    "Only a draft pipeline version can be modified; " +
                        "version ${stored.id} is ${stored.status.displayName}."
                }
                require(pipeline.id == stored.pipelineId) {
                    "Pipeline ${pipeline.id} does not match version pipeline ${stored.pipelineId}."
                }
                saveDraft(stored, PipelineDefinition.of(pipeline))
            }
        }

        /**
         * Deletes a draft [version]. Published and archived versions cannot be discarded.
         *
         * @throws IllegalStateException if [version] no longer exists or is not a draft.
         */
        fun discardDraft(version: PipelineVersion) {
            db {
                val stored = requireStored(version)
                check(stored.status == PipelineVersionStatus.DRAFT) {
                    "Only a draft pipeline version can be discarded; " +
                        "version ${stored.id} is ${stored.status.displayName}."
                }
                delete(stored)
            }
        }

        /**
         * Publishes a draft [version], archiving any previously published version of its pipeline.
         *
         * @throws IllegalStateException if [version] no longer exists, is not a draft, or fails its digest check.
         * @throws IllegalArgumentException if a recognizer in the draft is not usable.
         */
        fun publish(version: PipelineVersion, clock: Clock = Clock.systemUTC()): PipelineVersion {
            return db {
                val stored = requireStored(version)
                check(stored.status == PipelineVersionStatus.DRAFT) {
                    "Only a draft pipeline version can be published; " +
                        "version ${stored.id} is ${stored.status.displayName}."
                }
                CompiledPipeline(stored.read())
                val now = clock.instant()
                archiveCurrentPublished(stored.pipelineId, now)
                stored.status = PipelineVersionStatus.PUBLISHED
                stored.publishedAt = now
                stored.archivedAt = null
                update(stored)
            }
        }

        /**
         * Freezes [pipeline] as it is now and publishes it. When a draft exists for [pipeline], its definition is
         * refreshed and promoted to published. Otherwise returns the current published version unchanged when
         * nothing differs from it, or archives the current published version and creates a new published version.
         *
         * @throws IllegalArgumentException if the pipeline cannot be frozen or a recognizer in it is not usable.
         */
        fun publish(pipeline: ClassificationPipeline, clock: Clock = Clock.systemUTC()): PipelineVersion {
            return db {
                val definition = PipelineDefinition.of(pipeline)
                CompiledPipeline(definition)
                val text = definition.toJsonString()
                val digest = digestOf(text)
                val draft = findDraft(pipeline.id)
                if (draft != null) {
                    val now = clock.instant()
                    archiveCurrentPublished(pipeline.id, now)
                    draft.definition = text
                    draft.digest = digest
                    draft.status = PipelineVersionStatus.PUBLISHED
                    draft.publishedAt = now
                    draft.archivedAt = null
                    update(draft)
                } else {
                    val currentPublished = findPublished(pipeline.id)
                    if (currentPublished != null && currentPublished.digest == digest) {
                        currentPublished
                    } else {
                        val now = clock.instant()
                        if (currentPublished != null) {
                            currentPublished.status = PipelineVersionStatus.ARCHIVED
                            currentPublished.archivedAt = now
                            update(currentPublished)
                        }
                        val number = (latest(pipeline.id)?.number ?: 0) + 1
                        create(
                            PipelineVersion(
                                pipelineId = pipeline.id,
                                number = number,
                                status = PipelineVersionStatus.PUBLISHED,
                                digest = digest,
                                definition = text,
                                publishedAt = now,
                            ),
                        )
                    }
                }
            }
        }

        /**
         * Archives a published [version]. The version remains immutable and runnable for historical
         * reproducibility, and is no longer the pipeline's active published version.
         *
         * @throws IllegalStateException if [version] no longer exists or is not published.
         */
        fun archive(version: PipelineVersion, clock: Clock = Clock.systemUTC()): PipelineVersion {
            return db {
                val stored = requireStored(version)
                check(stored.status == PipelineVersionStatus.PUBLISHED) {
                    "Only a published pipeline version can be archived; " +
                        "version ${stored.id} is ${stored.status.displayName}."
                }
                stored.status = PipelineVersionStatus.ARCHIVED
                stored.archivedAt = clock.instant()
                update(stored)
            }
        }

        private fun requireStored(version: PipelineVersion): PipelineVersion {
            check(version.linkedToDb) { "Pipeline version has not been persisted." }
            return checkNotNull(findById(version.id)) {
                "Pipeline version ${version.id} does not exist."
            }
        }

        private fun archiveCurrentPublished(pipelineId: UUID, archivedAt: Instant) {
            val current = findPublished(pipelineId)
                ?: return
            current.status = PipelineVersionStatus.ARCHIVED
            current.archivedAt = archivedAt
            update(current)
        }

        private fun digestOf(text: String): String {
            val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return HexFormat.of().formatHex(hash)
        }
    }
}
