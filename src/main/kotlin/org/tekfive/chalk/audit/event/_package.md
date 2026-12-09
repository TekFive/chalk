# org.tekfive.chalk.audit.event

This package records events an application declares, such as a sign-in, a failed sign-in, or an exported report.
The entries go to their own chain, named `event`, and get the same protection as every other audit entry.

An application declares each kind of event in code and records one when it happens. The package names two kinds
of its own, for content that was anonymized and for anonymized content that was restored.

## Terms

| Term | Meaning |
| --- | --- |
| Event kind | One kind of event, declared in code: its ID, its label, and the limits on how it may be handled. |
| Setting | The stored handling of one kind: how long its entries are kept, and whether it is recorded. |
| Occurrence | One event as the caller describes it: the kind, who did it, to what, and any attributes. |
| Attribute | A named detail of an occurrence, such as the source address. Stored encrypted. |
| Searchable attribute | An attribute a kind declares can be searched by value. Its value is fingerprinted. |
| Unknown actor | The actor of an event done by someone the application could not identify. |
| Summary | A count and a time range on one entry that stands for many events of its kind. |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `EventKind`, `EventResources` (EventKind.kt) | A kind as code declares it, and the resource type its setting's history is kept under. |
| `EventKindSetting`, `EventHandling` (EventKindSetting.kt) | The stored setting of a kind, and a snapshot of every setting with the kinds' limits applied. |
| `Occurrence`, `OccurrenceSummary` (Occurrence.kt) | What a caller passes to record an event. |
| `EventAudit` (EventAudit.kt) | Records an occurrence, and counts the ones a caller let through without a record. |
| `AnonymizationEvents` (AnonymizationEvents.kt) | Records each anonymization and each restore as an event, when an application passes it to an anonymizer and a mapping. |
| `EventPayload` (EventPayload.kt) | Writes and reads the payload of an event entry. |
| `AttributeFingerprinter`, `AttributeFingerprint` (AttributeFingerprinter.kt) | Turns an attribute value into a keyed hash. |
| `EventAuditIndex`, `EventAttributeFingerprints` (EventAuditIndex.kt) | Makes entries searchable by attribute value once they are in the chain. |
| `EventAuditSchema` (EventAuditSchema.kt) | Creates the tables. |

## Database tables

| Table name | Code | Description |
| --- | --- | --- |
| `event_kind_settings` | EventKindSetting.kt | One row per event kind: its retention days and whether it is recorded. |
| `event_attribute_fingerprints` | EventAuditIndex.kt | One row per searchable attribute of an entry: the entry and the value's fingerprint. |

The entries themselves are in `event_entries` and `event_payloads`, which the `audit` package creates for the chain.

## Architecture

### Declaring and recording an event

```kotlin
val signInFailed = EventKind(
    id = UUID.fromString("..."),
    key = "sign-in.failed",
    name = "Sign-in failed",
    minimumRetentionDays = 365,
    isAlwaysRecorded = true,
    searchableAttributes = setOf("sourceAddress"),
)

events.record(
    Occurrence(
        kind = signInFailed,
        actor = AuditResources.unknownActor,
        decision = AuditDecision.DENIED,
        target = account,
        attributes = mapOf("sourceAddress" to address),
    ),
)
```

An entry carries the kind's ID in its header and the kind's key as its action. `EventKindSetting.install` creates
the setting of each declared kind at startup and leaves existing settings as they are.

### Anonymization and restore events

`AnonymizationEvents` is the recorder the `anonymization` package asks for. An application that wants the ledger
behind its anonymizer passes one in, and leaves it out otherwise.

```kotlin
val ledger = AnonymizationEvents(events, actor = { currentUser() })
val anonymizer = Anonymizer.load(classifier, profile, key, recorder = ledger)
val mapping = AnonymizationMapping(ledger)
```

| Kind | Key | Recorded when | Can be turned off |
| --- | --- | --- | --- |
| Content anonymized | `anonymization.anonymized` | A call to the anonymizer returns. | yes |
| Anonymized content restored | `anonymization.restored` | A mapping put at least one original back. | no |

- An entry's attributes hold how many values were replaced or restored, in all and for each data type by its id.
  An anonymization also says how many parts were handed over, how many had a gap, and whether a mapping kept the
  originals. No attribute holds content.
- The actor is asked for on each entry, on the thread that did the work, so one anonymizer can serve many users.
- When the entry cannot be held, the anonymizer or the mapping throws and returns nothing. Restored originals are
  never handed back unrecorded.
- Add `AnonymizationEvents.KINDS` to the kinds given to `EventKindSetting.install`.

### What is code and what is data

| Decided in code, by the kind | Decided in data, by the setting |
| --- | --- |
| That the kind exists, and its ID and key | How many days its entries are kept, or that they are kept for good |
| The fewest days its entries may be kept | Whether the kind is recorded |
| Whether it can be turned off | |
| Which attributes are searchable | |

A kind is code because it exists only where code records it. Its handling is data so an administrator can change
it without a release. `EventKindSetting.change` refuses a value outside the kind's limits, and every change is
recorded on the change chain under the kind's ID.

`EventHandling` applies the limits again when a setting is read. A row edited by a statement run directly against
the database therefore cannot turn off a kind that must be recorded, or shorten its retention below the minimum.

A kind with no setting is recorded, with the default retention. Losing events is the worse mistake.

### When an event cannot be recorded

```mermaid
flowchart TD
    A[record] --> B{Is the kind recorded?}
    B -- no --> C[Return null]
    B -- yes --> D{Can the entry be held?}
    D -- yes --> E[Return the entry ID]
    D -- no --> F[Throw AuditUnavailableException]
    F --> G{Does the caller go on?}
    G -- no --> H[The operation fails]
    G -- yes --> I[continuedWithout]
    I --> J[A gap marker is recorded with the next event that can be held]
```

The package does not decide whether an operation may go on without a record. Only the caller knows that: a
successful sign-in should not go through unrecorded, and a wrong password can. This differs from the data audit,
where the sensitivity level of the data decides.

The gap marker gives the number of events missed, their count by kind key, and the time of the first and last.
The count is kept in memory, so a process that stops before the stage returns leaves only its log lines.

### Someone the application cannot identify

`AuditResources.unknownActor` is the actor of an event with no known actor. When a failed sign-in named a real
account, pass the account as the target, so every attempt against it is found by one search. Put what was typed in
an attribute. It can hold a password typed into the wrong field, and attributes are stored encrypted.

### Searching by an attribute value

```mermaid
sequenceDiagram
    participant C as Caller
    participant E as EventAudit
    participant S as Stage
    participant R as Relay
    participant I as EventAuditIndex
    C->>E: record(occurrence)
    E->>E: fingerprint each searchable attribute
    E->>S: hold the entry, fingerprints in its payload
    R->>S: drain
    R->>I: index(entry)
    I->>I: store entry ID and fingerprints
```

- Recording an event writes nothing to the database except through the stage, so events can be recorded while
  the database is unreachable when the stage is a file stage.
- The fingerprint covers the attribute's name and not the kind. A search for an address finds every kind of event
  from it.
- Values are compared after trimming and lowercasing. Pass a value with several written forms, such as an IPv6
  address, in one form every time.
- Give the fingerprinter a keyset kept apart from the encryption keys. It may be the keyset the data audit uses:
  the two kinds of fingerprint cannot collide.

### Many events in one entry

A guessing attack can produce more events than are useful to keep one by one. The caller counts them and records
one occurrence with an `OccurrenceSummary`. Counting is the caller's work, because it needs state on every
attempt that the caller usually already has for locking an account.

### Retention

An entry's retention is set when it is written, from the kind's setting at that moment. Changing a setting does
not reach back to earlier entries. `AuditPruner` on the events chain removes the payloads of expired entries; pass
it `EventAuditIndex.forget` so their fingerprints go too. A pruned entry still shows the kind, the actor, the
target, the decision, and the time.

## TODO

- Run the relay and pruning for the events chain on a schedule.
- Normalize attribute values by a declared rule, so an address written two ways is one value.

## FAQs

**Why is there no event kind table that an administrator can add rows to?**
A row would do nothing until code recorded events of that kind. Declaring kinds in code keeps the list equal to
what the application can record.

**Why does the library not decide whether to block when an entry cannot be held?**
For data, the answer depends on how sensitive the data is, which the ledger computes. For an event, it depends on
the operation, which only the caller knows.
