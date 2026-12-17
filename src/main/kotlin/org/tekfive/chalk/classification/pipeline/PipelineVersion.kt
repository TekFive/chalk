package org.tekfive.chalk.classification.pipeline

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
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
 * One version of a [ClassificationPipeline] in its lifecycle: [PipelineVersionStatus.DRAFT],
 * [PipelineVersionStatus.PUBLISHED], or [PipelineVersionStatus.ARCHIVED]. Each version owns its context settings and
 * [PipelineStage] rows. While in draft those settings and stages are editable; publishing validates and freezes them
 * into [definition] with its SHA-256 [digest] and locks the version permanently.
 */
class PipelineVersion(
    val pipelineId: UUID,
    /** Counts the pipeline's versions from 1. */
    val number: Int,
    /** Where this version sits in its lifecycle. */
    var status: PipelineVersionStatus,
    /** How many words before a match are searched for a data type's context terms. */
    var contextWindow: Int = DEFAULT_CONTEXT_WINDOW,
    /** Added to a match's score when a context term is found. */
    var contextBoost: Double = DEFAULT_CONTEXT_BOOST,
    /** The least score a match has once a context term is found. */
    var contextFloor: Double = DEFAULT_CONTEXT_FLOOR,
    /** The SHA-256 of [definition] in hex. Null while [status] is [PipelineVersionStatus.DRAFT]. */
    var digest: String? = null,
    /** A [PipelineDefinition] as JSON text. The digest covers these exact characters. Null while draft. */
    var definition: String? = null,
    var publishedAt: Instant? = null,
    var archivedAt: Instant? = null,
) : UuidData() {
    /**
     * Parses the frozen [PipelineDefinition] of a published or archived version after verifying its [digest].
     *
     * @throws IllegalStateException if this version is a draft, lacks a stored definition or digest, or its stored
     * definition no longer matches its digest.
     */
    fun read(): PipelineDefinition {
        check(status != PipelineVersionStatus.DRAFT) {
            "A draft pipeline version has no frozen definition until it is published."
        }
        val storedDefinition = checkNotNull(definition) {
            "Pipeline version $id has no stored definition."
        }
        val storedDigest = checkNotNull(digest) {
            "Pipeline version $id has no stored digest."
        }
        check(digestOf(storedDefinition) == storedDigest) {
            "Pipeline version $id does not match its digest."
        }
        return PipelineDefinition.fromJson(Json.parse(storedDefinition).reqObj)
    }

    companion object : UuidDataTable<PipelineVersion>("classification_pipeline_versions") {
        const val DEFAULT_CONTEXT_WINDOW = 5
        const val DEFAULT_CONTEXT_BOOST = 0.35
        const val DEFAULT_CONTEXT_FLOOR = 0.4
        private const val DIGEST_SIZE = 64

        // A pipeline that has versions cannot be deleted: audit entries name those versions by digest.
        val pipelineId = fkey(PipelineVersion::pipelineId, ClassificationPipeline, onDelete = ReferenceOption.RESTRICT)
        val number = column(PipelineVersion::number)
        val status = column(PipelineVersion::status)
        val contextWindow = column(PipelineVersion::contextWindow)
        val contextBoost = column(PipelineVersion::contextBoost)
        val contextFloor = column(PipelineVersion::contextFloor)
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
            check("classification_pipeline_versions_context_window_check") { contextWindow greaterEq 0 }
            check("classification_pipeline_versions_context_boost_check") {
                (contextBoost greaterEq 0.0) and (contextBoost lessEq 1.0)
            }
            check("classification_pipeline_versions_context_floor_check") {
                (contextFloor greaterEq 0.0) and (contextFloor lessEq 1.0)
            }
            check("classification_pipeline_versions_status_timestamps_check") {
                (
                    (status eq PipelineVersionStatus.DRAFT) and
                        digest.isNull() and
                        definition.isNull() and
                        publishedAt.isNull() and
                        archivedAt.isNull()
                    ) or
                    (
                        (status eq PipelineVersionStatus.PUBLISHED) and
                            digest.isNotNull() and
                            definition.isNotNull() and
                            publishedAt.isNotNull() and
                            archivedAt.isNull()
                        ) or
                    (
                        (status eq PipelineVersionStatus.ARCHIVED) and
                            digest.isNotNull() and
                            definition.isNotNull() and
                            publishedAt.isNotNull() and
                            archivedAt.isNotNull()
                        )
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
                    (PipelineVersion.digest eq digest) and publishedAt.isNotNull(),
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
         * Creates a blank draft version for [pipeline] with the given context settings. A pipeline may hold at most
         * one draft at a time.
         *
         * @throws IllegalStateException if [pipeline] has not been persisted or already has a draft version.
         * @throws IllegalArgumentException if any context setting is out of range.
         */
        fun createDraft(
            pipeline: ClassificationPipeline,
            contextWindow: Int = DEFAULT_CONTEXT_WINDOW,
            contextBoost: Double = DEFAULT_CONTEXT_BOOST,
            contextFloor: Double = DEFAULT_CONTEXT_FLOOR,
        ): PipelineVersion {
            validateContextSettings(contextWindow, contextBoost, contextFloor)
            return db {
                check(pipeline.linkedToDb) { "Classification pipeline has not been persisted." }
                check(findDraft(pipeline.id) == null) {
                    "Pipeline ${pipeline.id} already has a draft version."
                }
                val number = (latest(pipeline.id)?.number ?: 0) + 1
                create(
                    PipelineVersion(
                        pipelineId = pipeline.id,
                        number = number,
                        status = PipelineVersionStatus.DRAFT,
                        contextWindow = contextWindow,
                        contextBoost = contextBoost,
                        contextFloor = contextFloor,
                    ),
                )
            }
        }

        /**
         * Creates a new draft version for [source]'s pipeline by copying [source]'s context settings, stages, and
         * listed stage data types.
         *
         * @throws IllegalStateException if [source] does not exist or its pipeline already has a draft version.
         */
        fun createDraftFrom(source: PipelineVersion): PipelineVersion {
            return db {
                val storedSource = requireStored(source)
                check(findDraft(storedSource.pipelineId) == null) {
                    "Pipeline ${storedSource.pipelineId} already has a draft version."
                }
                val number = (latest(storedSource.pipelineId)?.number ?: 0) + 1
                val draft = create(
                    PipelineVersion(
                        pipelineId = storedSource.pipelineId,
                        number = number,
                        status = PipelineVersionStatus.DRAFT,
                        contextWindow = storedSource.contextWindow,
                        contextBoost = storedSource.contextBoost,
                        contextFloor = storedSource.contextFloor,
                    ),
                )
                for (stage in PipelineStage.findByVersion(storedSource.id)) {
                    val dataTypeIds = PipelineStage.dataTypeIds(stage.id)
                    val copy = PipelineStage(
                        pipelineVersionId = draft.id,
                        position = stage.position,
                        name = stage.name,
                        scoreThreshold = stage.scoreThreshold,
                        kind = stage.kind,
                        model = stage.model,
                    )
                    PipelineStage.define(copy, dataTypeIds)
                }
                draft
            }
        }

        /**
         * Updates the context settings of a draft [version].
         *
         * @throws IllegalStateException if [version] no longer exists or is not a draft.
         * @throws IllegalArgumentException if any context setting is out of range.
         */
        fun updateDraft(version: PipelineVersion): PipelineVersion {
            validateContextSettings(version.contextWindow, version.contextBoost, version.contextFloor)
            return db {
                val stored = requireStored(version)
                check(stored.status == PipelineVersionStatus.DRAFT) {
                    "Only a draft pipeline version can be modified; " +
                        "version ${stored.id} is ${stored.status.displayName}."
                }
                stored.contextWindow = version.contextWindow
                stored.contextBoost = version.contextBoost
                stored.contextFloor = version.contextFloor
                update(stored)
            }
        }

        /**
         * Deletes a draft [version] along with its stages. Published and archived versions cannot be discarded.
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
                for (stage in PipelineStage.findByVersion(stored.id)) {
                    PipelineStageDataTypes.deleteWhere { aId eq stage.id }
                }
                delete(stored)
            }
        }

        /**
         * Freezes a draft [version]'s context settings and stages into its stored [definition] and [digest],
         * validates every stage, archives any previously published version of its pipeline, and promotes [version]
         * to [PipelineVersionStatus.PUBLISHED].
         *
         * @throws IllegalStateException if [version] no longer exists or is not a draft.
         * @throws IllegalArgumentException if a stage cannot be frozen or a recognizer in it is not usable.
         */
        fun publish(version: PipelineVersion, clock: Clock = Clock.systemUTC()): PipelineVersion {
            return db {
                val stored = requireStored(version)
                check(stored.status == PipelineVersionStatus.DRAFT) {
                    "Only a draft pipeline version can be published; " +
                        "version ${stored.id} is ${stored.status.displayName}."
                }
                val definition = PipelineDefinition.of(stored)
                CompiledPipeline(definition)
                val text = definition.toJsonString()
                val digest = digestOf(text)
                val now = clock.instant()
                archiveCurrentPublished(stored.pipelineId, now)
                stored.definition = text
                stored.digest = digest
                stored.status = PipelineVersionStatus.PUBLISHED
                stored.publishedAt = now
                stored.archivedAt = null
                update(stored)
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

        private fun validateContextSettings(contextWindow: Int, contextBoost: Double, contextFloor: Double) {
            require(contextWindow >= 0) { "Context window must be 0 or greater." }
            require(contextBoost in 0.0..1.0) { "Context boost must be between 0 and 1." }
            require(contextFloor in 0.0..1.0) { "Context floor must be between 0 and 1." }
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
