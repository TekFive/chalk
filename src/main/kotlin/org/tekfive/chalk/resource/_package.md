# org.tekfive.chalk.resource

This package names the things a record can be about, and gives a table whose every change must say who made it.
It knows nothing about where a change is recorded. The table hands each change to its subclass, and the subclass
decides: the classification package passes it to a recorder the application names, and the audit ledger in
`org.tekfive.chalk.audit` writes it to the change chain.

It never depends on the audit ledger, so classification can be used without one.

## Terms

| Term | Meaning | Example |
| --- | --- | --- |
| Resource type | A kind of thing, with an ID that never changes. | User, data type, dataset |
| Resource reference | A pointer to one thing: its type and its ID. | The user `a1b2` |
| Actor | The person or system making a change. | The administrator who renamed a data type |
| Recorded table | A table that cannot be written without an actor. | `data_types` |
| Recorded change | One create, update, or delete: who, on what, and the values before and after. | |
| Secret property | A property whose value is never kept. A change to it is recorded by name only. | A pairing secret |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `ResourceType`, `ResourceRef` (ResourceRef.kt) | A kind of resource, and a pointer to one resource. |
| `RecordedTable` (RecordedTable.kt) | The base class of every table whose writes name an actor. It builds each change and hands it to `record`. |
| `RecordedChange`, `ChangeRecorder` (RecordedChange.kt) | One change, and the base class of anything that takes changes. |
| `ChangeValues` (ChangeValues.kt) | Builds the before and after values a change carries. |

This package has no tables.

## Architecture

### One change, from the caller to its record

```mermaid
flowchart LR
    A[Caller: create, update, or delete with an actor] --> B[RecordedTable]
    B --> C[Writes the row]
    B --> D[Builds a RecordedChange]
    D --> E{Subclass's record}
    E -- PolicyTable --> F[The recorder named with PolicyChanges]
    E -- AuditedTable --> G[The change chain]
```

- **No actor, no write.** The write methods Keep provides that take no actor are compile errors on a recorded
  table, and they throw if reached another way.
- **The record is made in the same transaction as the write.** If `record` throws, the write is rolled back.
- **An update that changes nothing records nothing.**
- **Secret values are never kept.** A change to a property listed in `secretProperties` says only that it changed.

### What a subclass decides

| Member | Use |
| --- | --- |
| `record` | Where a change goes. Required. |
| `secretProperties` | Properties whose values are never kept. |
| `resourceId` | The ID a row's history is kept under. The default is the row's own ID. |
| `policyVersionAfterChange` | The policy version a change produces, for a table whose rows decide how data is handled. |
| `related` argument of `create` and `delete` | Values that belong to the row but are stored outside it, such as the rows of a join table. |

`recordedValues` returns what a row's record would hold now. The audit ledger compares it with a row's history to
find rows changed by a statement run directly against the database.
