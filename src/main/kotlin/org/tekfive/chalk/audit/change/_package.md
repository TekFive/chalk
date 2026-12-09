# org.tekfive.chalk.audit.change

This package records who changed a row and what the row held before and after. A table that extends
`AuditedTable` cannot be written without naming the person or system making the change, and every change leaves an
entry bound for the change chain.

The rule that a write names its actor, and the values a change carries, come from `RecordedTable` in
`org.tekfive.chalk.resource`. This package adds where the change goes.

## Terms

| Term | Meaning |
| --- | --- |
| Change audit | The history of who changed something, with its values before and after. |
| Audited table | A table whose creates, updates, and deletes are each recorded. |
| Secret property | A property whose value is never kept in an entry. A change to it is recorded by name only. |
| Marker | A row written with a change that proves the change committed. |
| Recovery | The step that settles entries a stopped process left pending. |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `AuditedTable` (AuditedTable.kt) | The base class for audited tables: a recorded table whose changes go to the change chain. |
| `ChangeAudit` (ChangeAudit.kt) | Holds the stage audited tables write to, and builds each entry. While it is started, it is also the recorder of classification policy changes. |
| `PendingChanges` (PendingChanges.kt) | Confirms or discards a transaction's entries when the transaction ends. |
| `ChangeMarkers` (ChangeMarkers.kt) | The marker table. |
| `ChangeAuditRecovery` (ChangeAuditRecovery.kt) | Settles entries left pending, and removes old markers. |
| `ChangeAuditSchema` (ChangeAuditSchema.kt) | Creates the marker table. |
| `RowProblem`, `RowStanding`, `RecordedRows` (RowVerification.kt) | A row that disagrees with its history, and the replay of a table's entries that finds it. |

## Database tables

| Table name | Code | Description |
| --- | --- | --- |
| `change_audit_markers` | ChangeMarkers.kt | One row per change entry, committed together with the change it describes. |

## Architecture

### Declaring an audited table

An entity's companion object extends `AuditedTable` and names its resource type. Callers pass the actor on every
write.

```kotlin
class Device(val serial: String, var label: String) : UuidData() {
    companion object : AuditedTable<Device>("devices", ResourceTypes.device) {
        val serial = column(Device::serial, maxSize = 64)
        val label = column(Device::label, maxSize = 64)
    }
}

Device.create(Device("SN-1", "Ward 3"), actor)
```

The write methods inherited from Keep that take no actor are marked as compile errors on an audited table, and
throw if reached another way.

The classification policy tables are not audited tables, because their package does not depend on this one. They
hand their changes to a recorder, and `ChangeAudit.start` names one that writes them to the change chain exactly
as an audited table's changes are written. `ChangeAudit.verifyRows` checks their rows against the chain.

### What an entry holds

| Change | `before` | `after` |
| --- | --- | --- |
| Create | absent | every property |
| Update | the properties that changed | the same properties, with their new values |
| Delete | every property | absent |

- An update reads the stored row before and after writing, and records the difference. An update that changes
  nothing leaves no entry.
- A changed secret property appears in a `redacted` list of names. Its value appears nowhere.
- Decimals and whole numbers past 2^53 are kept as text, because audit hashes cannot hold them exactly as numbers.

The payload can hold sensitive values. It is encrypted in the stage and in the chain.

Every entry of one outermost transaction carries the same action ID, so several changes made by one request read
as one action.

### What a table can adjust

| Member | Use |
| --- | --- |
| `secretProperties` | Properties whose values are never kept. |
| `resourceId` | The ID a row's history is kept under. The default is the row's own ID. |
| `policyVersionAfterChange` | Returns the policy version a change produces, for a table whose rows decide how data is handled. The entry carries it. |
| `related` argument of `create` and `delete` | Values that belong to the row but are stored outside it, such as the rows of a join table. They are recorded with the row's own values. |

### Finding changes made outside this class

A statement run directly against the database changes a row without leaving an entry. `AuditedTable.verifyRows`
finds such rows. It replays the table's entries from the change chain to get what each row should hold, and
compares that with the table.

| Standing | Meaning |
| --- | --- |
| Differs | The row holds values its history does not record. The problem names the properties. |
| Not recorded | The row exists, and its history has no entry for it or says it was removed. |
| Missing | The history says the row exists, and it does not. |
| Unreadable | An entry of the row's history has no payload, so the row cannot be checked. |

- Run the relay first. A change whose entry is still in a stage is reported as a difference.
- Secret properties are not compared, because their values are never recorded.
- Values passed as `related` are not compared, because they are stored outside the row.

### How a change and its entry stay together

```mermaid
sequenceDiagram
    participant C as Caller
    participant T as AuditedTable
    participant D as Database
    participant S as Stage
    C->>T: update(data, actor)
    T->>D: write the row and a marker
    T->>S: hold(entry, PENDING)
    Note over D: the transaction commits
    T->>S: confirm(entryId)
```

- If holding the entry fails, the write throws and the transaction rolls back. A change is never committed
  without an entry.
- If the transaction rolls back, the entry is discarded.
- If audit is not started, every write to an audited table throws.
- A nested transaction is a savepoint. Its entries are confirmed only when the outermost transaction commits, and
  discarded if the nested transaction rolls back.

### Recovery after a stopped process

A process can stop after an entry is held and before it is confirmed or discarded. `ChangeAuditRecovery.run`
settles each entry that has been pending longer than `CHANGE_AUDIT_RECOVERY_GRACE_SECONDS`.

```mermaid
flowchart TD
    A[Pending entry past the grace period] --> B[Try to insert a marker with the entry's ID]
    B --> C{Did the insert succeed?}
    C -- no, a committed marker exists --> D[The change committed: confirm the entry]
    C -- yes --> E[The change never committed: discard the entry]
```

The insert waits while the change's own transaction is still open, because that transaction holds an uncommitted
marker with the same ID. An entry is therefore never judged before its change has ended, however long the change
takes.

Recovery also removes markers older than twice the grace period.

A stage on local disk belongs to one host, so recovery for it must run on that host.

### One stage for the process

Tables are singletons, so they cannot each be given a stage. `ChangeAudit.start` sets the stage once at startup,
and `ChangeAudit.stop` clears it.

## TODO

- Run recovery, the relay, and row verification on a schedule.
- Record changes to join tables. A table can pass join rows as `related` values on create and delete only.
- Record an explicit row ID on create.

## FAQs

**Why read the row from the database for the before and after values?**
The object in memory can be out of date, and Keep writes only the properties it sees as changed. Reading the row on
both sides of the write records what the database held.

**Why a marker table and not a check of the changed row?**
A deleted row and a row that was never created look the same, and a later change can hide an earlier one. A marker
answers one question for one entry.

**What is not recorded?**
Statements written directly against the table, and rows removed by a database cascade.
