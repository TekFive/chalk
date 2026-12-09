package org.tekfive.chalk.classification

import org.tekfive.chalk.resource.ChangeRecorder
import org.tekfive.chalk.resource.RecordedChange
import org.tekfive.chalk.resource.ResourceType
import java.util.UUID

/** Keeps every policy change it is handed, in order, for a test to read. */
class RecordedChanges : ChangeRecorder() {
    val changes = mutableListOf<RecordedChange>()

    override fun record(change: RecordedChange) {
        changes.add(change)
    }
}

object ClassificationFixtures {
    val user = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0001"), "User")
}
