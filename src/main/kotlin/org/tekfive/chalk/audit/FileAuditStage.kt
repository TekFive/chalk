package org.tekfive.chalk.audit

import com.google.crypto.tink.Aead
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.time.Instant
import java.util.UUID

/**
 * Holds entries as encrypted files under one directory on the local disk, one file per entry.
 *
 * An entry on a lost disk is lost with it. Use this stage where the permanent store can be unreachable and that
 * limit is acceptable.
 */
class FileAuditStage(
    directory: Path,
    aead: Aead,
) : AuditStage {
    private val seal = EntrySeal(aead)
    private val incoming = Files.createDirectories(directory.resolve("incoming"))
    private val pending = Files.createDirectories(directory.resolve("pending"))
    private val confirmed = Files.createDirectories(directory.resolve("confirmed"))
    private val rejected = Files.createDirectories(directory.resolve("rejected"))

    override fun hold(entry: AuditEntry, state: StagedState) {
        val sealed = seal.seal(entry)

        // A reader must never see a partly written file, so the bytes reach disk under another name first.
        val partial = incoming.resolve(fileName(entry.entryId))
        FileChannel.open(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(sealed)
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
            channel.force(true)
        }

        val target = directoryFor(state)
        Files.move(partial, target.resolve(fileName(entry.entryId)), StandardCopyOption.ATOMIC_MOVE)
        sync(target)
    }

    override fun confirm(entryId: UUID) {
        val name = fileName(entryId)
        try {
            Files.move(pending.resolve(name), confirmed.resolve(name), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: NoSuchFileException) {
            return
        }
        sync(confirmed)
        sync(pending)
    }

    override fun discard(entryId: UUID) {
        Files.deleteIfExists(pending.resolve(fileName(entryId)))
        sync(pending)
    }

    override fun drain(sink: (AuditEntry) -> Unit): Int {
        var delivered = 0
        var setAside = 0
        for (file in sortedFiles(confirmed)) {
            if (deliver(file, sink)) {
                Files.delete(file)
                delivered++
            } else {
                Files.move(file, rejected.resolve(file.fileName), StandardCopyOption.ATOMIC_MOVE)
                setAside++
            }
        }
        if (setAside > 0) {
            sync(rejected)
        }
        if (delivered + setAside > 0) {
            sync(confirmed)
        }
        return delivered
    }

    // Returns false for an entry that cannot be written as it is. The log names the file only, never its content.
    private fun deliver(file: Path, sink: (AuditEntry) -> Unit): Boolean {
        val entry = try {
            read(file)
        } catch (failure: GeneralSecurityException) {
            log.error("Audit entry file {} cannot be decrypted and was set aside.", file.fileName, failure)
            return false
        } catch (failure: RuntimeException) {
            // A file that decrypts but does not parse will not parse on a later run either.
            log.error("Audit entry file {} cannot be read and was set aside.", file.fileName, failure)
            return false
        }

        try {
            sink(entry)
        } catch (failure: AuditEntryRejectedException) {
            log.error("Audit entry {} was rejected and set aside.", entry.entryId, failure)
            return false
        }
        return true
    }

    override fun requeueRejected(): Int {
        var requeued = 0
        for (file in sortedFiles(rejected)) {
            Files.move(file, confirmed.resolve(file.fileName), StandardCopyOption.ATOMIC_MOVE)
            requeued++
        }
        if (requeued > 0) {
            sync(confirmed)
            sync(rejected)
        }
        return requeued
    }

    override fun backlog(): StageBacklog {
        val waiting = sortedFiles(confirmed)
        var oldest: Instant? = null
        for (file in waiting) {
            val heldAt = Files.getLastModifiedTime(file).toInstant()
            if (oldest == null || heldAt.isBefore(oldest)) {
                oldest = heldAt
            }
        }
        return StageBacklog(
            pending = sortedFiles(pending).size,
            confirmed = waiting.size,
            rejected = sortedFiles(rejected).size,
            oldestConfirmedAt = oldest,
        )
    }

    override fun findPending(heldBefore: Instant): List<AuditEntry> {
        val entries = mutableListOf<AuditEntry>()
        for (file in sortedFiles(pending)) {
            val heldAt = Files.getLastModifiedTime(file).toInstant()
            if (heldAt.isBefore(heldBefore)) {
                entries.add(read(file))
            }
        }
        return entries
    }

    private fun read(file: Path): AuditEntry {
        val entryId = UUID.fromString(file.fileName.toString().removeSuffix(FILE_SUFFIX))
        return seal.open(entryId, Files.readAllBytes(file))
    }

    // Entry IDs are time-ordered UUIDs, so sorting file names gives creation order.
    private fun sortedFiles(directory: Path): List<Path> {
        return Files.list(directory).use { stream -> stream.sorted().toList() }
    }

    private fun directoryFor(state: StagedState): Path {
        return when (state) {
            StagedState.PENDING -> pending
            StagedState.CONFIRMED -> confirmed
        }
    }

    // A rename is durable only once its directory is flushed.
    private fun sync(directory: Path) {
        FileChannel.open(directory, StandardOpenOption.READ).use { channel -> channel.force(true) }
    }

    private fun fileName(entryId: UUID): String {
        return "$entryId$FILE_SUFFIX"
    }

    companion object {
        private const val FILE_SUFFIX = ".entry"
        private val log = LoggerFactory.getLogger(FileAuditStage::class.java)
    }
}
