# org.tekfive.chalk.audit.data

This package records where sensitive data came from, who saw it, how it changed, and where it went. It never
stores the data. It stores which records and fields were involved, and a keyed fingerprint of the values people
need to search by.

There is one exception. Where an entry point says so, it keeps the reference to what each row is about, such as a
medical record number, encrypted under its own key. That is what lets a later report say whose data something
happened to.

## Terms

| Term | Meaning |
| --- | --- |
| Data audit | The history of where data came from, who saw it, and where it went. |
| Record | One piece of source data brought into the system, such as one patient record from one import. |
| Batch | A record that stands for many rows of one shape, such as 10,000 rows of a large load. |
| Row | One item of a batch, named by its position from zero. A record that is not a batch has one row. |
| Field | A place in a record, named by a path such as `patient.ssn`, with the data types stated for it. |
| Touched fields | The part of a record one operation touched: the record, some or all of its paths, and some or all of its rows. The code calls this `DataSubject`, and a payload lists it under `subjects`. It is not the subject below. |
| Row set | Some rows of a record, written as ranges such as `0-4,9`. |
| Subject | Whatever a row is about, such as a patient, an order, or a device. |
| Subject reference | A subject's ID in the system the data came from, such as a medical record number. |
| Subject definition | What an entry point says about its data: which path holds the reference, what kind of thing it identifies, which system it belongs to, and whether a row without one is refused. |
| Subject number | The small number a row uses to point at its subject. |
| Holder | A resource that has data for a time, such as a workflow run. |
| Fingerprint | A keyed hash of a value, so the value can be searched for without being stored. |
| Key version | One key in the fingerprint keyset. Each fingerprint remembers which made it. |
| Lineage | A link saying one field was made from another. |
| Record link | A link saying one record was made from another, and how their rows line up. |
| Row map | The part of a record link that says which rows of the derived record came from which rows of the other. |
| Certain, possible | A link with a row map that names rows is certain. A link without one is possible: any row of one record may be behind any row of the other. |
| Step output | A record that came out of a step whose work cannot be followed field by field, such as a language model's answer. |
| Counterparty | Anything data is sent to. Its rating is the strictest level it may receive. |
| Permit | Proof that a disclosure was recorded before it happened. |
| Gap marker | An entry that counts the entries that could not be recorded while the stage was unreachable. |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `DataAudit` (DataAudit.kt) | The methods callers use to record what happens to data. |
| `DataRecord`, `DataRecordField`, `DataRecordLabels` (DataRecord.kt) | A record, the data types of its fields, and its labels. |
| `DataSubject`, `FieldRef`, `LineageEdge` (DataSubject.kt) | How callers name records, fields, and derivations. |
| `RowSet` (RowSet.kt) | The rows of a record an operation covered. |
| `RowReach`, `RowMatch`, `ReachedRecords` (RowReach.kt) | The rows of each record a trace reached, and how an operation's rows meet them. |
| `RowWalk` (RowWalk.kt) | Follows links from some rows, forward or backward, carrying them through each row map. |
| `CoveredSubjects` (CoveredSubjects.kt) | The subjects some rows are about, by number, split into certain and possible. |
| `RemovedValues`, `RemovedValue` (RemovedValues.kt) | The rows whose value at a path was taken out while other rows kept theirs. |
| `Fingerprinter`, `Fingerprint` (Fingerprinter.kt) | Makes fingerprints, and the candidates to search with. |
| `RecordTracking`, `TouchedData`, `StoredData`, `DerivedData` (RecordTracking.kt) | Reads and writes the tracking tables, and works out what an operation touched and its level. |
| `FoundValues` (FoundValues.kt) | Collects the fingerprints of values a classifier finds inside longer text, so a record can be searched by them. |
| `DataFingerprints`, `PlacedFingerprint`, `FingerprintMatch` (DataFingerprints.kt) | The stored fingerprints, the row each value was in, and when each value was held. |
| `SubjectDefinition`, `SubjectMissingException` (SubjectDefinition.kt) | Where an entry point's subject references are, and the refusal when a required one is missing. |
| `ReferenceCipher` (ReferenceCipher.kt) | Encrypts subject references and opens them again. |
| `SubjectReference` (SubjectReference.kt) | A subject with its reference opened. |
| `SubjectTracking`, `AssignedSubjects` (SubjectTracking.kt) | Finds the subject of each row being brought in, and makes the digest of a record's subjects. |
| `SubjectDictionary`, `SubjectEntry`, `RowReference` (SubjectDictionary.kt) | Every subject, stored once, with its encrypted reference. |
| `SubjectValues`, `SubjectValue` (SubjectValues.kt) | The fingerprints of each subject's searchable values, stored once per subject. |
| `RecordSubjects`, `SubjectRow` (RecordSubjects.kt) | Which subject each row of a record is about. |
| `PackedNumbers` (PackedNumbers.kt) | Packs a record's subject numbers into a few bytes per row. |
| `DataLineage` (DataLineage.kt) | The stored links between fields. |
| `RowMap`, `RecordLinkKind` (RowMap.kt) | How the rows of a derived record line up with the rows of a record it was made from. |
| `RecordLinks`, `StoredLink` (RecordLinks.kt) | The stored links between records, with their row maps. |
| `DataStepInput` (DataStepInput.kt) | The fields a step had received before it produced a record. |
| `DataAuditIndex`, `DataEntrySubjects`, `IndexedEntry` (DataEntrySubjects.kt) | Which records each chain entry touched, and what a search narrows by, for search. |
| `RecordPruner`, `RecordPruneResult` (RecordPruner.kt) | Removes what is tracked about records nothing needs any more, and the subjects no record is about. |
| `TrackingVerifier`, `TrackingVerification`, `TrackingMismatch` (TrackingVerifier.kt) | Compares the tracking tables with the digests the chain's entries hold. |
| `DataDisclosures`, `UnresolvedDisclosure` (DataDisclosures.kt) | Each started disclosure and how it ended. |
| `DisclosureReconciliation` (DisclosureReconciliation.kt) | Reports disclosures that have no recorded outcome. |
| `DataAuditPayload` (DataAuditPayload.kt) | Builds and reads entry payloads. |
| `TrackedData`, `RecordLink`, `LinkedRecords` (TrackedData.kt) | What the `search` package reads from the tracking tables, and the records it finds linked. |
| `DisclosurePermit`, `DisclosureDeniedException` (DisclosurePermit.kt) | The permit, and the refusal when a counterparty may not receive the data. |
| `DataAuditSchema` (DataAuditSchema.kt) | Creates the tables. |

## Database tables

| Table name | Code | Description |
| --- | --- | --- |
| `data_records` | DataRecord.kt | One row per record: its source, how many rows it stands for, whether it was fully classified, and until when its tracking is kept. |
| `data_record_fields` | DataRecord.kt | One row per path and data type of a record. `removed_at` is set when the value is taken out of the record. |
| `data_record_labels` | DataRecord.kt | The labels of a record. |
| `data_removed_values` | RemovedValues.kt | One row per removal of a value from some rows of a record: the path, the rows, and when. |
| `data_fingerprints` | DataFingerprints.kt | A fingerprint, its key version, the record, row, and path the value was in, and when the value was added and replaced or removed. |
| `data_subjects` | SubjectDictionary.kt | One row per subject: its number, kind, source system, the fingerprint of its reference, and the reference itself, encrypted. |
| `data_subject_values` | SubjectValues.kt | One row per searchable value a subject has had: the fingerprint and when it was first seen. |
| `data_record_subjects` | RecordSubjects.kt | One row per record brought in with a subject definition: the definition, and the subject number of every row, packed. |
| `data_entry_subjects` | DataEntrySubjects.kt | Which records each data chain entry touched, with the entry's sequence number, event type, decision, and time. |
| `data_lineage` | DataLineage.kt | One row per link between two fields. |
| `data_record_links` | RecordLinks.kt | One row per derivation and record it was made from: the kind of link and its packed row map. |
| `data_step_inputs` | DataStepInput.kt | One row per field a step had received before it produced a record. |
| `data_disclosures` | DataDisclosures.kt | One row per started disclosure, with its outcome once known. |

None of these tables holds a readable value from the data. `data_subjects.reference` holds subject references,
encrypted. Despite its name, `data_entry_subjects` is about touched fields, not subjects.

## Architecture

### What callers record

| Method | Event type | Meaning |
| --- | --- | --- |
| `bringIn` | Entered | New data entered the system from a source. Creates the record. |
| `bringInBatch` | Entered | Many rows of one shape entered from a source. Creates one record for all of them. |
| `acquire` | Acquired | A holder received data already in the system. |
| `release` | Released | A holder no longer has the data. |
| `access` | Accessed | Someone saw the data, or tried to and was refused. |
| `addValues` | Value added | A value was put in a field of a record that had none there. |
| `changeValue` | Value changed | A tracked value was replaced. |
| `removeValue` | Value removed | A tracked value was taken out of its record. |
| `applyLabel` | Label applied | A label was put on a record. |
| `removeLabel` | Label removed | A label was taken off a record. |
| `derive`, `deriveBatch` | Derived | Fields were made from other fields. |
| `disclose` | Disclosed | Data was sent outside the system, or a send was refused. |

Each call holds an entry for the `data` chain in a stage. The relay writes it to the chain later.

Every entry carries:

- the records and paths it touched, with the paths spelled out. A record the caller named without paths is marked
  `whole`, and its paths are the fields it had at that moment.
- the rows it covered, for a record the caller named rows of. See "Operations that name rows" below.
- the sensitivity level and failure mode that applied.
- the labels the touched records carried at that moment.
- the policy version in force, in the entry's header.
- the moment its retention ends, in the header: the event's time plus the retention period of the level. A level
  with no period gives an entry that is kept for good.

### Bringing data in

`bringIn` takes the classification of the data and its values.

```mermaid
flowchart TD
    A[Classified data and values] --> B[Create the record and its fields]
    B --> C{Is the field's data type searchable?}
    C -- yes --> D[Normalize the value and store its fingerprint]
    C -- no --> E[Store nothing about the value]
    D --> F[Hold an Entered entry]
    E --> F
```

The entry's payload lists every classification statement with its source, so the history shows whether a person or
a classifier said a field was an SSN, and which classifier version. The values are used for fingerprinting and then
dropped.

Entering is not holding. A process that takes the data records that with `acquire`.

### Bringing in many rows at once

One record, its field rows, and one chain entry for every row is too much for a load of millions of rows.
`bringInBatch` brings in a batch: one record and one entry for many rows that have the same fields.

| | A record per row | One batch of 10,000 rows |
| --- | --- | --- |
| `data_records` rows | 10,000 | 1 |
| `data_record_fields` rows, for 20 fields | 200,000 | 20 |
| Chain entries | 10,000 | 1 |
| `data_fingerprints` rows, per searchable field | 10,000 | 10,000 |

- The classification is given once and holds for every row. A path that holds a data type in only some rows is
  stated for the whole batch, so the batch is never handled more loosely than its strictest row.
- Values are given by path, as a list with one value for each row in order. Each searchable value is
  fingerprinted with its row, so a search by value leads to the row and not only to the batch.
- A row with no value, or with a value that has no standard form, gets no fingerprint. The other rows keep their
  positions.
- A batch has at most `DATA_AUDIT_BATCH_MAX_ROWS` rows. A larger load is brought in as several batches.

A batch is a record. `acquire`, `access`, `release`, and `disclose` take it like any other record. They cover
all of its rows, or the rows the caller names. The label methods always cover the whole record. The methods that
work on single values behave as follows:

| Method | On a batch |
| --- | --- |
| `changeValue` | Needs the row that changed. Without one it is refused, because a path alone does not say which row. |
| `removeValue` | Removes the value from the rows the caller names, or from every row when none are named. |
| `derive` with `into` | Refused. It carries one value for a path. `deriveBatch` adds fields to a batch. |
| `derive` from a batch | Allowed. The output is a record of one row, linked to the batch with no claim about which rows. |
| `deriveBatch` | Makes a batch from other records, or adds fields to one, and says how the rows line up. |

### Operations that name rows

An officer who opens one patient's row in a batch of 5,000 saw one row. An entry that named only the batch would
say they saw 5,000. A caller says which rows with a `RowSet` on the touched fields.

```kotlin
// A page showed rows 50 to 99 of the batch, and only these two columns.
val page = DataSubject(batch.id, setOf("patient.name", "patient.dob"), RowSet.range(50, 99))
audit.access(viewer, listOf(page))

// One row's Social Security number was corrected.
audit.changeValue(clerk, FieldRef(batch.id, "patient.ssn"), newValue = corrected, row = 17)
```

| Operation | With no rows named | With rows named |
| --- | --- | --- |
| `access`, `disclose`, `acquire`, `release` | Covers every row | Covers those rows |
| `changeValue` | Allowed only on a record of one row | Changes that row's value |
| `removeValue` | Takes the value out of every row | Takes it out of those rows |

- **The rows are written in the entry itself**, as text such as `50-99`. They are covered by the chain's hashes
  like the rest of the payload, and they leave with the payload when its retention ends. No table repeats them.
- **Rows that follow each other cost a few characters.** A page, a range, or one row is small however large the
  batch. Rows scattered across a batch cost a few characters each.
- **A row the record does not have is refused**, and nothing is recorded. A batch made by a filter has only the
  rows the filter kept, so a row the filter dropped cannot be named on it.
- **One operation names one set of rows for a record.** Two touched fields of the same record with different rows
  are refused. Make two calls.
- **A subject with no rows means every row**, as before. An entry never says less than what happened because a
  caller left rows out.

A value taken out of some rows:

- ends the fingerprints of those rows only. A search by the old value still finds each row and when it lost the
  value.
- is listed in `data_removed_values`, which is how a row found through its subject shows when it lost the value.
- no longer counts for an operation on only those rows: the field is left out of the entry and of the level.
- ends the field itself once no row has a value, exactly as removing every row at once does.

Changing a value in a row that no longer has one is refused.

### Subjects

A report such as "whose birthdates were sent to this system" needs to know who each row is about. Workflows do
not keep the data, so the audit history is the only place that can say.

A caller passes a `SubjectDefinition` to `bringIn` or `bringInBatch`:

| Part | Meaning |
| --- | --- |
| `path` | The path whose value is the reference. Its data type must have `subjectReference` set. |
| `kind` | What the reference identifies, such as a patient. |
| `system` | The system whose ID it is. The same reference from two systems names two subjects. |
| `isRequired` | Whether data with a row that has no reference is refused. |

```mermaid
flowchart TD
    A[Rows and a subject definition] --> B[Fingerprint each row's reference]
    B --> C{Any row without a reference?}
    C -- yes, and one is required --> D[Refuse: nothing stored, no entry]
    C -- no, or not required --> E[Look the references up in the dictionary]
    E --> F[Add the subjects not seen before, with the reference encrypted]
    F --> G[Store the subject number of every row with the record]
    G --> H[Store each row's searchable values with its subject]
    H --> I[Hold an Entered entry with the digest of the subjects]
```

What is stored, and how often:

| Stored | Table | How often |
| --- | --- | --- |
| The subject, with its encrypted reference | `data_subjects` | Once per subject, ever |
| A searchable value of the subject, as a fingerprint | `data_subject_values` | Once per value per subject |
| Which subject each row is about | `data_record_subjects` | Every record, a few bytes per row |

So a nightly load of the same patients stores the patients once. Each later night adds only the packed list of
numbers for each batch.

- **A subject is the same subject across key rotations.** It is looked up under every fingerprint key still in
  the keyset, and its values likewise, so a rotation does not store anything twice.
- **A row with no reference has no subject.** That is a row whose reference is missing, blank, or has no standard
  form. It keeps a fingerprint of its own for each searchable value, as a record without a definition does.
- **A value that changes is added.** `changeValue` on a row with a subject adds the new value to the subject and
  leaves the old one. Both lead to the subject, and a search says the match is not certain.
- **The reference is tied to its subject.** It is encrypted together with the subject's kind, system, and
  fingerprint, so a stored reference cannot be opened in the place of another subject's.
- **The entry cannot be contradicted unnoticed.** Its payload holds a digest of the fingerprints of every row's
  subject, in row order. `TrackedData.findSubjectDigest` recomputes it from the tables. A difference means a row
  was pointed at another subject after the entry was written.

The entry's payload names the path, kind, and system, says whether a reference was required, and counts the rows
that had none. It never holds a reference.

Use a keyset for `ReferenceCipher` that is kept apart from the fingerprint keys and from the keys that protect
chain payloads. A reference such as a medical record number is regulated data by itself.

One subject definition applies to a record, so a row has at most one subject.

### A value added later

A record does not have to come in complete. A field can be empty when its record is brought in and filled in
later, and a value that was removed can be put back. `addValues` records that: it takes the classification of the
added fields and their values, as `bringIn` does, for a record that exists.

- The added fields count toward the level of every later operation on the record.
- A searchable value gets its fingerprint, or is added to the row's subject when the row has one.
- A field that already has a value is left as it is. `changeValue` replaces a value.
- It works on a record of one row. `deriveBatch` adds fields to a batch.
- The entry names the fields and lists the classification statements with their sources. It holds no value.

### A value that changes or is removed

Neither entry holds the old or the new value. The table below is for a row with no subject. For a row with a
subject, see "Subjects" above.

| Call | Fingerprint of the old value | The field |
| --- | --- | --- |
| `changeValue` | Kept, with an end time. | Stays. A searchable field gets a fingerprint of the new value. |
| `removeValue` | Kept, with an end time. | Kept and marked removed. |

- A search by the old value still finds the record, and shows when the record stopped holding it.
- After a removal, an operation on the whole record no longer includes the field, and the field no longer counts
  toward the record's level. Naming a removed field is handled at the strictest level, like any unknown path.
- The entry is held before the tracking tables change. If it cannot be held at a level that blocks, nothing
  changes and the caller must not change the value either.

### Labels on a record

`applyLabel` and `removeLabel` change the labels of one record and hold an entry naming the label and the actor.
The label counts toward the level of every later operation on the record. Entries written earlier keep the labels
of their time.

A change to a label's own definition, such as its name, is a change to the policy and goes to the change chain.

### Derived fields and copies

`derive` records that fields were made from other fields. The caller states what each new field is, as for data
that enters.

| `into` | Where the new fields go |
| --- | --- |
| A record ID | That record. A birth year made from a birthdate stays with its patient record. |
| Not given | A new record whose source is the scope, such as the workflow run. A copy made without some fields is a new record linked to the original. |

The output record takes every label of the input records, and is marked as not fully classified when an input
record is. A copy is never handled more loosely than what it was copied from.

The entry lists the outputs, each link with its transform, and the classification of the outputs.

### Rows of a derived batch

A step that works on many rows at once calls `deriveBatch`. Lineage says which field was made from which, once
for the whole batch. It does not say which rows. A filter that drops a patient before a send would still leave
that patient linked to the send. So `deriveBatch` takes a row map for each record the output was made from.

| Step | Row map | Stored per link | Link |
| --- | --- | --- | --- |
| Changes values and keeps the rows (rename, convert, mask) | `RowMap.SameRows` | Nothing | Certain |
| Filter, or one output of a step that routes rows | `RowMap.Filter`: kept or dropped, for each input row | One bit per input row | Certain |
| Makes several rows from one, or one side of a join | `RowMap.Parents`: the input row of each output row, or none | Two or three bytes per output row | Certain |
| Combines rows (a total, a summary), or cannot say | `RowMap.Combined` | Nothing | Possible |

```mermaid
flowchart LR
    A[Entry batch: 5 rows, each with a subject] -- Filter: rows 0, 2, 3 kept --> B[Batch of 3 rows]
    B -- Same rows --> C[Batch of 3 rows, masked]
    B -- Combined --> D[One row: a count]
```

- **Certain.** `RowMap.inputRowOf` and `outputRowsOf` lead from a row to the exact rows on the other side. Row 1
  of the entry batch above is known not to be in the masked batch.
- **Possible.** Every row of the input may be behind every row of the output. All five rows are possible for the
  count.
- **A join has one map for each input.** An output row with no match in one input has no parent there.
- **Fields added with `into`** line up with the record's own rows. A link from a record to itself is not stored,
  and `rowCount` must be the record's.
- **`derive`** makes one row. Between two records of one row the link is `SameRows`. From a batch it is
  `Combined`, because nothing says which row.
- **Only new searchable values are fingerprinted.** Pass `values` for values the step made. A value copied through
  is found by its fingerprint, or its subject, where it entered, and the links lead from there to the copy.
- **The entry cannot be contradicted unnoticed.** Its payload lists each link with a digest of the two records,
  the kind, and the row map. `TrackedData.findLinkDigests` recomputes them from the table. A link or map changed
  afterward matches no entry.

A derived batch has no subject list of its own. The subjects of its rows are those of the entry rows its links
lead back to.

### Output that cannot be traced

Some steps cannot say which input became which output. A language model that is sent a name and returns a summary
is one. `bringIn` takes `stepInputs` for this: the fields the step had received.

- The output is a new record with its own classification. No lineage is stored, because none is known.
- `data_step_inputs` marks the record as output of a step that received those fields. A search reports this as a
  link of kind `STEP_OUTPUT`, which is possible, never certain.
- The output's level comes from its own classification. Classify it with the same care as data from outside.

### The level of an operation

The sensitivity level is worked out from the fields an operation touches, taken together. Viewing a name alone can
be a lower level than viewing a name with a birthdate.

The strictest level is used when:

- a record involved was not fully classified, or
- the operation names a path the record does not have.

Each entry stores the level and the failure mode that applied.

The level of a disclosure is the level of the fields being sent. A birthdate sent alone is judged as a birthdate,
even when its record also holds, or once held, a Social Security number.

### When an entry cannot be held

| Failure mode of the level | What happens |
| --- | --- |
| Block | The call throws `AuditUnavailableException`. The caller must not go on. |
| Proceed | The call returns, the missing entry is logged as an error, and it is counted for a gap marker. |

An entry that reaches the stage is always written to its chain later, even when the chain is unreachable at that
moment. So an operation at a blocking level is refused only when no stage can take its entry.

The next entry that can be held is joined by a `Gap` entry. It gives the number of entries missed, their count by
action, and the time of the first and the last. The count is kept in memory, so a process that stops before the
stage returns leaves only its log lines.

### Disclosures

Sending data out takes three steps, and `disclose` runs all of them.

```mermaid
sequenceDiagram
    participant C as Caller
    participant A as DataAudit
    participant S as Stage
    C->>A: disclose(actor, counterparty, subjects) { permit -> send }
    A->>S: hold the intent entry
    A->>C: run send(permit)
    A->>S: hold the delivered or failed entry
```

- A `DisclosurePermit` can only be created by `disclose`. Code that sends data should take one as a parameter, so
  it cannot be called without the intent entry.
- The intent is held before anything is sent. Recording afterward would be too late, because the data would have
  left before the record existed.
- `permit.isRecorded` is false when the intent could not be held and the level allowed the send anyway.
- A failed send records `disclose.failed` with the exception's class name, then rethrows.

#### Counterparty ratings

Before the intent is held, `disclose` checks the counterparty's rating against the level of the fields being sent.

| Counterparty | What happens |
| --- | --- |
| Rated at or above the level | The disclosure goes on. |
| Rated below the level | A `disclose.denied` entry with reason `counterparty-rating` is held, and `DisclosureDeniedException` is thrown. |
| Not rated | The same, with reason `counterparty-unrated`. |

`send` is not run for a refused disclosure.

#### Disclosures with no outcome

A process can stop after the intent is held and before the outcome is. The history then shows an intent with
nothing after it, and nobody can know whether the data left.

`DataAuditIndex` keeps one row per intent in `data_disclosures` and fills in the outcome when its entry arrives.
`DisclosureReconciliation.run` returns the intents older than `DATA_AUDIT_DISCLOSURE_GRACE_SECONDS` that still
have none, and logs each. It never records an outcome of its own. Treat such data as sent.

### Fingerprints

A fingerprint is a keyed hash (HMAC-SHA-256 through a Tink PRF keyset) of:

- a fixed format name,
- the data type's ID,
- the normalization rule's ID,
- the value after its data type's normalization rule.

Equal text of two data types gives two different fingerprints.

The fingerprint key must be kept apart from the encryption keys. Anyone holding it can fingerprint every possible
Social Security number and reverse the table.

| Key in the keyset | Effect |
| --- | --- |
| The primary key | Makes every new fingerprint. |
| Another key still in the keyset | Its fingerprints can still be searched. |
| A key removed from the keyset | Its fingerprints can never be searched again. |

Stored fingerprints cannot be recomputed under a new key, because the values are not stored.

A fingerprint is never deleted when its value is replaced or removed. It gets an end time.

### Values inside longer text

A field is fingerprinted as one value. A Social Security number in the middle of a note is therefore not found by
a search for the number, unless the application gives the operation the values a classifier found in the note.

```kotlin
val found = audit.foundValues()
val inspection = classifier.inspect(values, found)
audit.bringIn(actor, source, inspection.classified, values, found = found)
```

```mermaid
flowchart TD
    A[Classifier examines a part] --> B{A pattern matches a value?}
    B -- yes --> C[The collector is handed the matched text]
    C --> D{Data type searchable, and the text has a standard form?}
    D -- no --> X[Nothing kept]
    D -- yes --> E[Keep the fingerprint. The text is dropped]
    E --> F[bringIn, changeValue, or derive stores it at the record and path]
```

- **The collector keeps fingerprints, never text.** `DataAudit.foundValues` makes one. Use it for one record.
- **Whether to collect is the application's choice.** Without a collector everything works as before, and fewer
  fingerprints are stored under the fingerprint key.
- **Only what a pattern found.** A model's answer is not collected, because it can take in words around the
  value. A value the classifier missed cannot be searched for, so a search with no result does not prove a text
  never held the value.
- **A found value leads to the record and path, not to a subject.** A number in a note about one patient can be
  someone else's, so it is not added to the row's subject.
- **A found value equal to the whole value is stored once.**
- **Replacing or removing the text ends its found values**, as it ends the fingerprint of the whole value. Pass
  a new collector to `changeValue` for the values found in the new text.
- **One row only.** `bringInBatch` and `deriveBatch` take no collector. A classifier decides a long table column
  from a sample of its cells, so the cells of a table are searched by their whole values.
- **At most `DATA_AUDIT_FOUND_VALUES_MAX` values for one collector.** `FoundValues.passedOver` counts the rest.

### Finding entries by record

An entry's payload lists the records it touched. `DataAuditIndex.index` copies that into `data_entry_subjects`
after the relay appends the entry, and updates `data_disclosures`. Pass it to `AuditRelay` as its after-append
step. The relay passes the entry's sequence number in its chain with it.

Each row also holds the entry's sequence number, event type, decision, and time. A search about records reads its
entries from here one page at a time, in sequence order, and applies its narrowing here. It then asks the chain
for the entries of that page only. Without this, a search would have to load the ID of every entry about a record
before it could read any of them.

`DataAuditIndex.forget` drops the rows of entries whose payloads were pruned. Pass it to `AuditPruner` as its
after-prune step. A record's fingerprints stay, so the value still leads to the record and its remaining entries.
It also drops the row of a disclosure whose outcome is known. A disclosure with no outcome stays reported.

### Checking the tracking tables against the chain

The chain's hashes cover its entries, not the tracking tables. An entry that brings data in holds a digest of the
subjects of the record's rows, and an entry that derives data holds a digest of each link and its row map.
`TrackingVerifier.verify` reads every `Entered` and `Derived` entry and compares those digests with the tables.

| It finds | It does not find |
| --- | --- |
| A row pointed at another subject | A link added without an entry |
| A subject list added to a record, or removed from it | Anything about an entry whose detail was pruned. It counts those. |
| A link or row map changed or removed | A change to the chain itself. Run `AuditChain.verify` first. |

It stops after `DATA_AUDIT_VERIFY_MAX_MISMATCHES` mismatches and says so. Its cost grows with the chain and with
the rows of the records, because the digest of a record's subjects reads every row's subject.

### Removing what is tracked about a record

`AuditPruner` removes entry payloads. `RecordPruner` removes the tracking rows those entries needed, once nothing
needs them. Run them in that order.

```mermaid
flowchart TD
    A[AuditPruner removes payloads whose retention ended] --> B[DataAuditIndex.forget drops their index rows]
    B --> C[RecordPruner finds records that pass every check]
    C --> D[Hold a Pruned entry with the counts]
    D --> E[Remove fields, labels, fingerprints, links, row maps, subject lists, and the records]
    E --> F[Remove subjects no remaining record is about, with their values and references]
```

A record is removed only when all of these hold:

| Check | Why |
| --- | --- |
| Its keep time has passed | A record in use is never removed. See below. |
| No entry about it still has its detail | The tracking rows are how a search finds those entries. |
| No remaining record was made from it | A report follows a derived row back to the subjects where the data came in. |

- **Keep time.** `data_records.keep_until` is set when the record is made, and every operation on the record
  moves it to after the moment that operation's entry may lose its detail. It is the operation's day, plus the
  retention period of the level, plus `DATA_AUDIT_RECORD_KEEP_EXTRA_DAYS`, rounded up to a whole day. The extra
  days cover an entry that waits in the stage. Rounding means a record is written at most once a day.
- **Kept for good.** An operation at a level with no retention period sets the keep time to none. The record
  and its subjects are then never removed, like the entry.
- **Chains of records.** A record others were made from goes in a later run than they do.
- **Subjects.** A subject is removed when no remaining record has a row about it. Its searchable values and its
  encrypted reference go with it. This is the only way a stored reference leaves the system.
- **The entry.** A `Pruned` entry with action `prune.records` is held before anything is removed. It names the
  actor and the number of records and subjects. Every trace lists it under `prunings`, including a trace that
  found nothing.
- **An operation on a removed record is refused,** like one on a record that never existed. The application
  brings the data in again if it still uses it.

Two things keep a run from removing something that is being used at that moment:

| Race | What prevents it |
| --- | --- |
| An operation touches a record while a run removes it | The run locks the record rows. The operation's update of the keep time waits, then finds the record gone and is refused. An operation that got in first has moved the keep time, and the run skips the record. |
| Data is brought in for a subject while a run removes the subject | The run locks the subjects table for its transaction. Bringing data in reads that table first, so it waits, and then adds the subject again. |

The lock on the subjects table also stops searches from reading subjects for that transaction. To keep it
short, the run reads which subjects other records use before it takes the lock, and under the lock reads only
the records added since.

### Tracking rows and the caller's transaction

Records, fields, labels, fingerprints, and lineage are written in their own transactions. They describe what happened to
the data, and that stays true when the caller's transaction later rolls back.

## TODO

- Let a row have more than one subject, such as a patient and an order. It needs a rule for which subject a
  row's searchable values belong to.
- Sweep for subjects that no record is about and that no pruning run removed. Two runs at the same moment can
  each leave a subject the other's records were about.
- Index a subject's records, if finding them by reading the packed lists becomes too slow.
- Find a link that was added to the tracking tables without an entry. `TrackingVerifier` checks only that what
  the entries recorded is still there.
- Run `TrackingVerifier` on a schedule.
- Let the output of an untraceable step say how its rows line up with what the step received, when the step can
  tell. `bringIn` with `stepInputs` always gives a possible link.
- Add classification statements to a field that already has a value, for a later manual review or classifier
  run. `addValues` adds a field that has no value yet.
- Run `AuditPruner` and `RecordPruner` on a schedule.
- Run `DisclosureReconciliation` on a schedule.
- Keep the count of missed entries somewhere that survives a restart.

## FAQs

**Why is a record's sensitivity level not stored on the record?**
The level depends on the rules, and the rules can change. It also depends on which fields an operation touches.
Each entry stores the level that applied when it was written.

**Why is a model's output not given the level of what the model received?**
The output may hold none of it, and a level that could never go down would spread to everything a workflow
produces. The record is marked instead, so an investigator sees the connection and can judge it.

**Why are field sets not shared between records?**
Rows that enter together share one field set as a batch. Separate records each keep their own field rows, which
is simpler and can be changed later without changing what callers see.
