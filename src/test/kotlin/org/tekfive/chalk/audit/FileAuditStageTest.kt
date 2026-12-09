package org.tekfive.chalk.audit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.tekfive.jfk.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

class FileAuditStageTest {
    @TempDir
    lateinit var directory: Path

    private val aead = AuditFixtures.newAead()

    private fun drainAll(stage: AuditStage): List<AuditEntry> {
        val delivered = mutableListOf<AuditEntry>()
        stage.drain { delivered.add(it) }
        return delivered
    }

    @Test
    fun `confirmed entries are delivered once, in creation order, with every field intact`() {
        val stage = FileAuditStage(directory, aead)
        val first = AuditFixtures.changed("change", "level-1", JsonObject(mapOf("name" to "Restricted", "rank" to 2)))
        val second = AuditFixtures.changed("change", "level-2")
        stage.hold(second, StagedState.CONFIRMED)
        stage.hold(first, StagedState.CONFIRMED)

        val delivered = drainAll(FileAuditStage(directory, aead))

        assertEquals(listOf(first, second), delivered)
        assertEquals(emptyList<AuditEntry>(), drainAll(stage))
    }

    @Test
    fun `a pending entry is delivered only after it is confirmed`() {
        val stage = FileAuditStage(directory, aead)
        val entry = AuditFixtures.changed("change", "level-1")
        stage.hold(entry, StagedState.PENDING)

        assertEquals(emptyList<AuditEntry>(), drainAll(stage))
        assertEquals(listOf(entry), stage.findPending(Instant.now().plusSeconds(60)))

        stage.confirm(entry.entryId)

        assertEquals(listOf(entry), drainAll(stage))
        assertEquals(emptyList<AuditEntry>(), stage.findPending(Instant.now().plusSeconds(60)))
    }

    @Test
    fun `a discarded entry is never delivered`() {
        val stage = FileAuditStage(directory, aead)
        val entry = AuditFixtures.changed("change", "level-1")
        stage.hold(entry, StagedState.PENDING)

        stage.discard(entry.entryId)
        stage.confirm(entry.entryId)

        assertEquals(emptyList<AuditEntry>(), drainAll(stage))
        assertEquals(emptyList<AuditEntry>(), stage.findPending(Instant.now().plusSeconds(60)))
    }

    @Test
    fun `an entry stays held when delivery fails`() {
        val stage = FileAuditStage(directory, aead)
        val entry = AuditFixtures.changed("change", "level-1")
        stage.hold(entry, StagedState.CONFIRMED)

        assertThrows(IllegalStateException::class.java) { stage.drain { error("chain unreachable") } }

        assertEquals(listOf(entry), drainAll(stage))
    }

    @Test
    fun `held files do not contain readable content and cannot be swapped`() {
        val stage = FileAuditStage(directory, aead)
        val first = AuditFixtures.changed("change", "level-1", JsonObject(mapOf("name" to "synthetic-secret-name")))
        val second = AuditFixtures.changed("change", "level-2")
        stage.hold(first, StagedState.CONFIRMED)
        stage.hold(second, StagedState.CONFIRMED)
        val confirmed = directory.resolve("confirmed")
        val firstFile = confirmed.resolve("${first.entryId}.entry")
        val secondFile = confirmed.resolve("${second.entryId}.entry")

        val stored = String(Files.readAllBytes(firstFile), Charsets.ISO_8859_1)
        assertFalse(stored.contains("synthetic-secret-name"))

        Files.write(firstFile, Files.readAllBytes(secondFile))
        assertEquals(listOf(second), drainAll(stage))
        assertEquals(1, stage.backlog().rejected)
    }

    @Test
    fun `a rejected entry is set aside without holding up later entries and can be requeued`() {
        val stage = FileAuditStage(directory, aead)
        val unknown = AuditFixtures.changed("unknown", "level-1")
        val known = AuditFixtures.changed("change", "level-2")
        stage.hold(unknown, StagedState.CONFIRMED)
        stage.hold(known, StagedState.CONFIRMED)
        assertEquals(2, stage.backlog().confirmed)

        val delivered = mutableListOf<AuditEntry>()
        stage.drain { entry ->
            if (entry.chain == "unknown") {
                throw AuditEntryRejectedException("synthetic rejection")
            }
            delivered.add(entry)
        }

        assertEquals(listOf(known), delivered)
        assertEquals(1, stage.backlog().rejected)
        assertEquals(0, stage.backlog().confirmed)
        assertEquals(1, stage.requeueRejected())
        assertEquals(listOf(unknown), drainAll(stage))
    }
}
