package org.tekfive.chalk.audit.change

import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.StagedState
import org.tekfive.chalk.classification.PolicyChanges
import org.tekfive.chalk.resource.ChangeRecorder
import org.tekfive.chalk.resource.RecordedChange
import org.tekfive.chalk.resource.RecordedTable
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.uuidV7
import org.tekfive.keep.db.db
import java.time.Clock

/**
 * Where audited tables send their change entries. One stage serves the whole process, because tables are
 * singletons and cannot be handed a stage of their own.
 *
 * While it is started, the classification policy tables record their changes here too, so a policy change is on
 * the change chain like any other.
 */
object ChangeAudit {
    /** The chain every change entry belongs to. */
    const val CHAIN = "change"

    @Volatile
    private var stage: AuditStage? = null

    @Volatile
    private var clock: Clock = Clock.systemUTC()

    fun start(stage: AuditStage, clock: Clock = Clock.systemUTC()) {
        check(this.stage == null) { "Change audit is already started." }
        this.clock = clock
        this.stage = stage
        PolicyChanges.recordWith(PolicyRecorder)
    }

    fun stop() {
        PolicyChanges.stopRecording()
        stage = null
    }

    /**
     * Holds an entry for a change made in the current transaction. The entry stays pending until that transaction
     * commits, and is discarded if it rolls back. Every entry of one outermost transaction carries the same action
     * ID, so the changes of one request read as one action.
     *
     * @throws IllegalStateException when change audit is not started, so a change is never written unrecorded.
     */
    internal fun record(change: RecordedChange) {
        val activeStage = checkNotNull(stage) { "Change audit is not started, so audited tables cannot be changed." }
        val transaction = TransactionManager.current()
        val entry = AuditEntry(
            entryId = uuidV7(),
            chain = CHAIN,
            eventType = EventType.CHANGED,
            action = change.action,
            actor = change.actor,
            decision = AuditDecision.ALLOWED,
            occurredAt = clock.instant(),
            target = change.target,
            policyVersion = change.policyVersion,
            actionId = PendingChanges.actionId(transaction),
            payload = change.payload,
        )

        // The marker goes first. Recovery treats a pending entry with no committed marker as rolled back, and
        // the uncommitted marker is what makes it wait for this transaction instead.
        ChangeMarkers.add(entry.entryId, entry.occurredAt)
        activeStage.hold(entry, StagedState.PENDING)
        PendingChanges.of(transaction, activeStage).add(entry.entryId)
    }

    /**
     * Compares every row of [table] with what the change chain says the row holds, and reports each one that
     * differs. A difference means a row was written, added, or removed without going through the table's own
     * methods, for example by a statement run directly against the database.
     *
     * Run the relay first: a change whose entry is still in a stage is reported as a difference. Secret
     * properties are not compared, because their values are never recorded. Reads the table and every entry
     * [chain] holds for it, so the cost grows with the table's history.
     */
    fun <D : UuidData> verifyRows(table: RecordedTable<D>, chain: AuditChain): List<RowProblem> {
        val recorded = RecordedRows.read(chain, table.resourceType)
        return db {
            val problems = mutableListOf<RowProblem>()
            val seen = mutableSetOf<String>()
            for (row in table.findAll()) {
                val resource = table.resourceOf(row)
                seen.add(resource.id)
                val problem = recorded.problemWith(resource.id, table.recordedValues(row))
                if (problem != null) {
                    problems.add(problem)
                }
            }
            problems + recorded.missingFrom(seen)
        }
    }

    private object PolicyRecorder : ChangeRecorder() {
        override fun record(change: RecordedChange) {
            ChangeAudit.record(change)
        }
    }
}
