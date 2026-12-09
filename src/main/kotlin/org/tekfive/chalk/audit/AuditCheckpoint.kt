package org.tekfive.chalk.audit

import org.tekfive.jfk.Json
import org.tekfive.jfk.JsonArray
import org.tekfive.jfk.JsonObject
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.UUID

/**
 * The last entry of each chain at one moment, taken together. Kept somewhere the database's own administrators
 * cannot change, it shows later whether a chain lost its tail, was replaced by an older copy, or was rewritten.
 */
class AuditCheckpoint(
    val id: UUID,
    val takenAt: Instant,
    val heads: List<ChainHead>,
) {
    fun toJsonObject(): JsonObject {
        val items = mutableListOf<JsonObject>()
        for (head in heads) {
            items.add(
                JsonObject(
                    mapOf("chain" to head.chain, "sequence" to head.sequence, "hash" to head.hash.toHexString()),
                ),
            )
        }
        return JsonObject(
            mapOf("id" to id.toString(), "takenAt" to takenAt.toEpochMilli(), "heads" to JsonArray(items)),
        )
    }

    companion object {
        fun fromJson(json: JsonObject): AuditCheckpoint {
            val heads = mutableListOf<ChainHead>()
            for (item in json.reqArray("heads").items) {
                val head = item.reqObj
                val hash = head.reqString("hash").hexToByteArray()
                heads.add(ChainHead(head.reqString("chain"), head.reqLong("sequence"), hash))
            }
            return AuditCheckpoint(json.reqUuid("id"), Instant.ofEpochMilli(json.reqLong("takenAt")), heads)
        }
    }
}

/**
 * Where checkpoints are kept. It must be outside the database the chains are in, or it protects against nothing
 * the chains do not already cover.
 */
abstract class CheckpointStore {
    /** Returns only after [checkpoint] is durable. */
    abstract fun save(checkpoint: AuditCheckpoint)

    /** The checkpoint taken last, or null when none was ever saved. */
    abstract fun latest(): AuditCheckpoint?
}

/**
 * Keeps each checkpoint as one file under a directory. Use a directory the database's administrators cannot write
 * to, such as a volume mounted from another system or one that only allows new files.
 *
 * The files are not signed, so anyone who can write to the directory can replace a checkpoint.
 */
class FileCheckpointStore(directory: Path) : CheckpointStore() {
    private val directory = Files.createDirectories(directory)

    override fun save(checkpoint: AuditCheckpoint) {
        val content = checkpoint.toJsonObject().toJsonString().toByteArray(Charsets.UTF_8)

        // A reader must never see a partly written checkpoint, so the bytes reach disk under another name first.
        val partial = directory.resolve("${checkpoint.id}$PARTIAL_SUFFIX")
        FileChannel.open(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(content)
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
            channel.force(true)
        }
        Files.move(partial, directory.resolve(fileName(checkpoint)), StandardCopyOption.ATOMIC_MOVE)
        FileChannel.open(directory, StandardOpenOption.READ).use { channel -> channel.force(true) }
    }

    override fun latest(): AuditCheckpoint? {
        val files = Files.list(directory).use { stream ->
            stream.filter { it.fileName.toString().endsWith(FILE_SUFFIX) }.sorted().toList()
        }
        val newest = files.lastOrNull() ?:
            return null
        return AuditCheckpoint.fromJson(Json.parse(Files.readString(newest)).reqObj)
    }

    // The time comes first and has a fixed width, so sorting file names gives the order the checkpoints were taken.
    private fun fileName(checkpoint: AuditCheckpoint): String {
        val takenAt = checkpoint.takenAt.toEpochMilli().toString().padStart(TIME_DIGITS, '0')
        return "$takenAt-${checkpoint.id}$FILE_SUFFIX"
    }

    companion object {
        private const val FILE_SUFFIX = ".checkpoint.json"
        private const val PARTIAL_SUFFIX = ".partial"
        private const val TIME_DIGITS = 15
    }
}
