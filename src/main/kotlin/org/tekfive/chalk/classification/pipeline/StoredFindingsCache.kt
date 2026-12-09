package org.tekfive.chalk.classification.pipeline

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.tekfive.keep.db.db
import java.time.Clock
import java.time.Instant

/**
 * One row per part whose findings are kept. The key is a keyed digest of the part's content, so the table holds
 * no text and cannot be searched for a known value without the cache's secret.
 */
internal object CachedFindings : Table("classification_cached_findings") {
    private const val DIGEST_SIZE = 64

    val contentKey = varchar("content_key", DIGEST_SIZE)
    val pipelineDigest = varchar("pipeline_digest", DIGEST_SIZE).index("classification_cached_findings_pipeline_ix")
    val entry = text("entry")
    val examinedAt = timestamp("examined_at").index("classification_cached_findings_examined_at_ix")

    override val primaryKey = PrimaryKey(contentKey)
}

/**
 * A findings cache kept in the database, so a document examined once is not examined again after a restart or by
 * another process. Every process that shares it is given the same [secret], which the application keeps with its
 * other keys.
 *
 * Entries are never changed: findings for the same content under the same version are always the same. They are
 * removed with [removeExaminedBefore] and [removeOfVersion].
 */
class StoredFindingsCache(secret: ByteArray, private val clock: Clock = Clock.systemUTC()) : FindingsCache(secret) {
    override fun read(key: String): String? {
        return db {
            val rows = CachedFindings.selectAll().where { CachedFindings.contentKey eq key }
            rows.firstOrNull()?.get(CachedFindings.entry)
        }
    }

    override fun write(key: String, pipelineDigest: String, entry: String) {
        db {
            // Two processes can examine the same content at once. The second finds the row there and leaves it.
            CachedFindings.insertIgnore { statement ->
                statement[contentKey] = key
                statement[CachedFindings.pipelineDigest] = pipelineDigest
                statement[CachedFindings.entry] = entry
                statement[examinedAt] = clock.instant()
            }
        }
    }

    /** Removes the entries written before [moment] and returns how many there were. */
    fun removeExaminedBefore(moment: Instant): Int {
        return db { CachedFindings.deleteWhere { examinedAt less moment } }
    }

    /** Removes the entries of the pipeline version with [pipelineDigest] and returns how many there were. */
    fun removeOfVersion(pipelineDigest: String): Int {
        return db { CachedFindings.deleteWhere { CachedFindings.pipelineDigest eq pipelineDigest } }
    }
}
