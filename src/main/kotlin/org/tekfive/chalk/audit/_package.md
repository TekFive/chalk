# org.tekfive.chalk.audit

This package keeps a record of what happened in the system that cannot be quietly changed afterward. Each record
says who did something, what they did it to, and when. Records are linked so that editing or removing one breaks
the link to the ones after it, and a check can find where.

The package knows nothing about workflows, patients, or any particular feature. Other code tells it what happened
using a small fixed vocabulary.

## Terms

| Term | Meaning |
| --- | --- |
| Entry | One record of something that happened. |
| Chain | One ordered, append-only history of entries. An application declares the chains it needs by name. |
| Resource type | A kind of thing in the system that can act, be changed, be viewed, or receive data. Declared in code. |
| Event type | What happened: changed, accessed, disclosed, and so on. A fixed list in code. |
| Actor | The resource that did it. |
| Target | The resource it was done to. |
| Context | A resource the actor was acting under, such as a workflow run. Optional. |
| Counterparty | A resource that data was delivered to. Optional. |
| Payload | Extra content of an entry, such as a copy of a changed record. Stored encrypted. |
| Stage | A durable holding place where an entry waits before it is written to its chain. |
| Head | The last entry of a chain: its sequence number and hash. |
| Checkpoint | The heads of several chains at one moment, kept outside the database. |
| Retention | How long an entry's payload must be kept. Each entry carries the moment its own retention ends. |
| Pruning | Removing the payloads of entries whose retention has ended. The entries stay. |
| Gap marker | An entry that counts the entries that could not be recorded while the stage was unreachable. |
| Unknown actor | The actor of an entry about something done by someone the application could not identify. |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `AuditEntry` (AuditEntry.kt) | One entry before it has a place in a chain, and its JSON form for a stage. |
| `EventType`, `AuditDecision` (EventType.kt) | The fixed event types, and whether the action was allowed or denied. |
| `AuditStage`, `StagedState`, `StageBacklog`, `AuditEntryRejectedException` (AuditStage.kt) | The contract for holding entries until they are chained. |
| `FileAuditStage` (FileAuditStage.kt) | A stage that keeps entries as encrypted files on the local disk. |
| `DatabaseAuditStage` (DatabaseAuditStage.kt) | A stage that keeps entries as encrypted rows in the database. |
| `EntrySeal` (EntrySeal.kt) | Encrypts a whole entry for a stage, and reads it back. |
| `AuditRelay` (AuditRelay.kt) | Moves confirmed entries from a stage into their chains. |
| `AuditChain`, `AuditVerification`, `AuditFilter`, `ChainedEntry`, `ChainHead` (AuditChain.kt) | A chain: appending, reading, finding entries, verifying, removing payloads, and creating its tables. |
| `AuditCheckpoint`, `CheckpointStore`, `FileCheckpointStore` (AuditCheckpoint.kt) | A checkpoint, the contract for keeping checkpoints, and a store that keeps each as a file. |
| `AuditVerifier`, `VerificationReport`, `ChainReport`, `CheckpointStanding`, `AssuranceTier` (AuditVerifier.kt) | Verifies chains together against the latest checkpoint, takes checkpoints, and says what the result does and does not cover. |
| `AuditPruner`, `PruneResult` (AuditPruner.kt) | Removes the payloads of entries whose retention has ended, and records that it did. |
| `AuditResources` (AuditResources.kt) | The resource type the ledger acts as when it writes an entry of its own, and the unknown actor. |
| `AuditUnavailableException` (AuditUnavailableException.kt) | Thrown when an entry cannot be held, so its operation has no record. |
| `MissedEntries`, `Gap` (MissedEntries.kt) | Counts entries that could not be held, and builds the gap marker for them. |
| `CanonicalJson` (CanonicalJson.kt) | Writes JSON so equal values always give the same bytes, which hashing needs. |

## Database tables

`<chain>` is the name the application gave the chain.

| Table name | Code | Description |
| --- | --- | --- |
| `<chain>_entries` | AuditChain.kt | One row per entry: who, what, when, and the hashes that link it to the entry before. |
| `<chain>_payloads` | AuditChain.kt | The encrypted payload of an entry, kept apart so it can be removed without breaking the chain. |
| `audit_stage_entries` | DatabaseAuditStage.kt | One row per entry waiting in a database stage: its state and its encrypted content. |

## Architecture

### How an entry reaches a chain

Code that records an entry never writes to a chain directly and never waits for one. It hands the entry to a stage,
and a relay writes it to the chain later.

```mermaid
sequenceDiagram
    participant C as Caller
    participant S as Stage
    participant R as Relay
    participant H as Chain
    C->>S: hold(entry, PENDING)
    Note over C: the change commits
    C->>S: confirm(entryId)
    R->>S: drain
    S->>R: confirmed entries, oldest first
    R->>H: append(entry)
```

- An entry about something that has already happened is held as `CONFIRMED` and needs no second step.
- An entry about a change that has not committed is held as `PENDING` before the commit. After the commit the
  caller confirms it. After a rollback the caller discards it.
- If `hold` throws, the caller must not go on with the operation. That is what keeps an operation from happening
  without a record.

### Entries left pending by a crash

A process can stop after holding a pending entry and before confirming or discarding it. The entry then stays
pending and is never delivered by itself. `AuditStage.findPending` returns such entries so that recovery code can
check whether each change really committed, and confirm or discard accordingly. The `change` subpackage does this
for changes to audited tables.

### A held entry is always written

Holding an entry is the only step that can fail the operation it describes. Once `hold` returns, the entry stays
in the stage until it is in its chain.

| What goes wrong | What happens |
| --- | --- |
| A chain cannot be reached | The relay run stops. The entry and those after it wait for the next run. |
| The relay stops partway | The entry is delivered again on the next run and stored once. |
| An entry can never be written as it is | It is set aside as rejected and logged, and the relay goes on. |

An entry is rejected when its file cannot be decrypted or parsed, when it names a chain the relay does not know,
or when the chain refuses its content. A rejected entry is kept until someone fixes the cause and calls
`AuditStage.requeueRejected`. `AuditStage.backlog` reports how many entries are pending, waiting, and rejected, and
how long the oldest has waited.

### Choosing a stage

| Stage | Survives | Does not survive |
| --- | --- | --- |
| `FileAuditStage` | The database being unreachable | Loss of the host's disk before the relay runs |
| `DatabaseAuditStage` | Loss of an application host | The database being unreachable: `hold` fails |

`DatabaseAuditStage` runs each call in its own transaction, so an entry held for a change that rolls back stays
held until it is discarded. A call made inside a transaction uses a second database connection for a moment.

### After an entry is appended

`AuditRelay` takes an optional step that runs for each entry once it is in its chain, and passes it the entry's
sequence number there. The `data` subpackage uses it to index entries by the records they touched. The step can run more than once for an entry, and if it throws, the
entry stays in the stage and is delivered again.

### Delivery can repeat

A stage removes an entry only after the relay has stored it, so a failure in between delivers the entry again.
Every entry has an ID from the moment it is created, and `AuditChain.append` stores an ID only once.

### The hash chain

Each entry stores the hash of the entry before it and its own hash. Its own hash covers:

- every field of the entry except the payload,
- its sequence number and the time it was written,
- the previous entry's hash,
- the hash of its payload, when it has one.

The hash is SHA-256 over the canonical JSON form of those fields. `AuditChain.verify` recomputes every hash from
the first entry and reports the first entry that is missing, out of place, or changed.

The payload is hashed with a random salt stored beside it. Removing a payload later leaves an entry that still
verifies, and the salt keeps a short payload from being guessed from its hash.

### Subpackages

| Package | Records | Chain |
| --- | --- | --- |
| `change` | Who changed a row, with its values before and after | `change` |
| `data` | Where sensitive data came from, who saw it, and where it went | `data` |
| `event` | Events the application declares, such as sign-ins | `event` |
| `search` | Nothing of its own: it answers questions from the chains | |

An `Occurred` entry carries the ID of its event kind in the header field `kindId`.

### Verifying without the key

`AuditChain.verify(headersOnly = true)` reads no payload. It still checks every header field and every link, so an
assessor can confirm the history is intact without being able to read its content. `AuditChain.withoutKey` opens a
chain for that purpose.

### Checkpoints

The hash chain alone cannot show that the end of a chain was cut off, or that the whole database was put back to
an older copy. Both leave a chain that verifies. A checkpoint kept outside the database closes that gap.

```mermaid
flowchart TD
    A[AuditVerifier.checkpoint] --> B{Does every chain verify?}
    B -- no --> C[Refuse: a checkpoint must not approve damage]
    B -- yes --> D[Save the head of every chain as one checkpoint]
    D --> E[Hold a Checkpointed entry on each chain]
```

`AuditVerifier.verify` verifies each chain and compares it with the latest checkpoint.

| Standing | Meaning |
| --- | --- |
| Matches | The chain still holds the checkpoint's entry, unchanged. |
| Rolled back | The chain is shorter than the checkpoint: its tail was removed or an older copy was restored. |
| Rewritten | The chain holds a different entry at the checkpoint's place. |
| Not covered | No checkpoint names this chain. |

- The chains are checked against one joint checkpoint, so putting one chain back while the others stay is seen.
- The report states its assurance tier. Without a checkpoint the tier is `LOCAL`, and its text says a removed
  tail and a restored copy are not detected. A chain cut that way passes at this tier.
- `FileCheckpointStore` keeps each checkpoint as a file. Put its directory where the database's administrators
  cannot write. The files are not signed.

### Retention and pruning

An entry can carry `retainUntil`, the earliest moment its payload may be removed. The data audit sets it from the
retention period of the sensitivity level in force. An entry with none is kept for good.

`AuditPruner.prune` takes event types and a time, and removes the payloads of matching older entries.

- An entry whose retention has not ended refuses the whole run. Nothing is removed.
- An entry with no retention period is skipped and counted.
- A `Pruned` entry naming the actor, the event types, and the range of sequence numbers is held before any
  payload is removed.
- One run removes at most `AUDIT_PRUNE_BATCH_SIZE` payloads.

The pruned entries keep their headers: who, what kind of event, when, and for which counterparty.

Removing payloads does not remove what the data audit tracks about records and subjects. `RecordPruner` in the
`data` subpackage does that, after the payloads are gone.

### Append-only tables

Database triggers reject every update and delete on `<chain>_entries`, and every update on `<chain>_payloads`. A
payload row can still be deleted, which is how expired content is removed while its entry stays.

### One writer at a time

`AuditChain.append` takes a PostgreSQL advisory lock named after the chain for the length of its own short
transaction, so two entries never claim the same position. Because callers go through a stage, only the relay
waits on this lock.

### Encryption

Payloads in the database and whole entries in a stage are encrypted with the key the application passes in.
Each ciphertext is bound to its entry ID, so content moved from one entry to another fails to decrypt.

### What the application supplies

The library never looks for a key. It reads no key file and no secret setting. The application loads each key the
way it protects its keys and passes it to a constructor. The library's own settings, read through `Ack`, are
limits and intervals only.

| Key | Type | Passed to | Used for |
| --- | --- | --- | --- |
| Entry key | Tink `Aead` | Every `AuditChain`, and the `DatabaseAuditStage` or `FileAuditStage` | Encrypting payloads in the chain and whole entries in the stage |
| Value fingerprint key | Tink `PrfSet` | `Fingerprinter`, which `DataAudit` and `AuditSearch` share | The keyed hash that lets a value be searched for without being stored |
| Attribute fingerprint key | Tink `PrfSet` | `AttributeFingerprinter`, for `EventAudit` and `EventSearch` | The same, for searchable attributes of events |
| Reference key | Tink `Aead` | `ReferenceCipher`, for `DataAudit` and `SubjectReferences` | Encrypting subject references such as medical record numbers, and opening them again |

- **Keep the fingerprint keys apart from the encryption keys.** Whoever holds a fingerprint key can fingerprint
  every possible value of a short data type and look each one up.
- **Keep the reference key apart from both.** It opens the only readable identifiers the history stores.
- **The stage and the chains may share an entry key or have one each.** The value and attribute fingerprint
  keys may be one keyset.
- **A keyset can hold several keys.** New content uses the primary key, and content made under an older key
  stays readable or searchable for as long as that key is in the keyset.

| Key lost or removed | Effect |
| --- | --- |
| Entry key | Payloads cannot be read. The chain still verifies from its headers. |
| A fingerprint key | Values fingerprinted under it can never be searched for again. |
| Reference key | Subject references cannot be read back. Subjects still count and link as before. |

Besides keys, the application passes the database handle, the stage it chose, and a function that returns the
current sensitivity policy.

### What the application decides

The library records what happened and answers questions about it. It does not decide who may ask.

| The library does | The application does |
| --- | --- |
| Records every search, report, and read of a reference before it returns anything, and refuses when it cannot record | Decides who may search, run a report, or read references |
| Takes the actor, a reason, and a context for each call, and keeps them in the entry | Requires an approval, a second person, or a time limit when its rules call for one, and passes the approval as the context |
| Returns results as plain objects | Shows, exports, or withholds them |
| Refuses a send to a counterparty whose rating is too low for the data, because the rating is part of the recorded policy | Sets the ratings and levels |

An application that refuses a call can record the refusal as an event with `EventAudit`.

### Numbers in canonical JSON

`CanonicalJson` accepts only whole numbers up to 2^53 and rejects anything else. Write a decimal or a larger number
as a string. This avoids the floating-point formatting rules of RFC 8785, where a small difference would change a
hash.

## TODO

- Sign checkpoints, so a checkpoint store that others can write to is still trustworthy.
- Take checkpoints, prune, and run the relay on a schedule, and report the backlog to operators.
- Signing and numbering of staged entries, so a file removed from a stage is noticed.
- Removing whole ranges of entries, not only their payloads.
- Report where each chain is placed and how it is sequenced, for an operator to inspect.

## FAQs

**Why does a caller not write to the chain in its own transaction?**
A chain accepts one writer at a time. Writing through a stage keeps callers from queueing behind each other, and
lets work continue while the permanent store is unreachable.

**Why is there no foreign key from payloads to entries?**
They are always written together in one transaction, and a foreign key would complicate removing payloads while
entries are protected from deletes.
