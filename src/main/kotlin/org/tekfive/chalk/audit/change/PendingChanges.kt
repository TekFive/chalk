package org.tekfive.chalk.audit.change

import org.tekfive.chalk.audit.AuditStage
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.slf4j.LoggerFactory
import org.tekfive.keep.data.uuidV7
import java.util.UUID

/**
 * The entries held for one transaction, resolved when that transaction ends.
 *
 * A nested transaction is a savepoint. Its commit does not make its changes permanent, so its entries pass to
 * the enclosing transaction and are confirmed only when the outermost one commits.
 */
internal class PendingChanges private constructor(
    private val stage: AuditStage,
) : StatementInterceptor {
    private val entryIds = mutableListOf<UUID>()

    fun add(entryId: UUID) {
        entryIds.add(entryId)
    }

    override fun afterCommit(transaction: Transaction) {
        val outer = (transaction as JdbcTransaction).outerTransaction
        if (outer != null) {
            of(outer, stage).entryIds.addAll(entryIds)
            entryIds.clear()
            return
        }

        // The change is already committed here. A failure leaves the entry pending for recovery to confirm,
        // and must not reach the caller as if the change had failed.
        for (entryId in entryIds) {
            try {
                stage.confirm(entryId)
            } catch (failure: Exception) {
                log.error("Could not confirm change audit entry {}. Recovery will confirm it.", entryId, failure)
            }
        }
        entryIds.clear()
    }

    override fun afterRollback(transaction: Transaction) {
        for (entryId in entryIds) {
            try {
                stage.discard(entryId)
            } catch (failure: Exception) {
                log.error("Could not discard change audit entry {}. Recovery will discard it.", entryId, failure)
            }
        }
        entryIds.clear()
    }

    companion object {
        private val log = LoggerFactory.getLogger(PendingChanges::class.java)
        private val key = Key<PendingChanges>()
        private val actionKey = Key<UUID>()

        /** One ID for everything changed under the outermost transaction that [transaction] belongs to. */
        fun actionId(transaction: JdbcTransaction): UUID {
            var outermost = transaction
            while (true) {
                val outer = outermost.outerTransaction ?:
                    break
                outermost = outer
            }

            val existing = outermost.getUserData(actionKey)
            if (existing != null) {
                return existing
            }
            val created = uuidV7()
            outermost.putUserData(actionKey, created)
            return created
        }

        fun of(transaction: JdbcTransaction, stage: AuditStage): PendingChanges {
            val existing = transaction.getUserData(key)
            if (existing != null) {
                return existing
            }

            val created = PendingChanges(stage)
            transaction.putUserData(key, created)
            transaction.registerInterceptor(created)
            return created
        }
    }
}
