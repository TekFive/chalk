# org.tekfive.chalk.classification

This package lets an organization describe its sensitive data in its own terms. An administrator names the kinds
of data the system handles, the markings that can be put on an item, and the levels of care data needs. Each level
can carry a filter that says which combinations of data types, labels, and categories call for that level. The audit
history uses the result to decide how carefully to record what happens to data.

Data types, labels, levels, and counterparty ratings are stored in the database and can be changed while the
system runs. Every change names who made it and is handed to a recorder the application names. The code also holds
a list of ready-made data types, the templates, which an administrator may add or ignore.

This package and its subpackages never depend on the audit ledger in `org.tekfive.chalk.audit`, so an application
can classify data and keep its own record of policy changes. An application that uses the ledger names the change
chain as the recorder.

## Terms

| Term | Meaning | Example |
| --- | --- | --- |
| Data type | What a piece of sensitive data is. | Social Security number, name, birthdate |
| Label | A marking on a whole item, whatever it contains. | "This document is CUI" |
| Sensitivity level | How carefully data must be handled, and the filter that chooses it. | Restricted, internal |
| Filter | A monotonic expression of data types, labels, and categories on a level. | Direct identity and clinical data together are restricted |
| Counterparty rating | The strictest level something outside the system may be sent. | The billing system may receive restricted data |
| Policy | The data types, labels, levels, filters, and ratings taken together. | |
| Policy version | A count of the changes made to the policy. | Version 6 is the policy after its sixth change |
| Classified data | What is known about one piece of data: its data types by path, its labels, and who or what stated each. | A patient record whose `ssn` a person marked as SSN |
| Path | A place in a piece of data. | `patient.ssn` |
| Source | Who or what stated a data type or label. | A named person, or a classifier version |
| Template | A ready-made data type defined in code, with the recognizers that find it in data. | US Social Security Number |
| Label template | A ready-made label defined in code, with the recognizers that find its marking on a document. | CUI |
| Marking | What a document prints to say how it must be handled. | The banner `CUI//SP-CTI` in a page header |
| Category | The broad kind of data a data type belongs to. | Direct identity, clinical, secret |
| Normalization rule | How a value is put in one standard form before it is fingerprinted. | Digits only |

"Classification" means data types, labels, and sensitivity levels together.

## Code

| Type (File) | Responsibility |
| --- | --- |
| `DataType` (DataType.kt) | A data type, its category, whether its values can be searched for in the audit history, its normalization rule, its optional `icon`, and the template it came from, if any. |
| `DataCategory` (DataCategory.kt) | The fixed list of categories a data type can belong to. |
| `DataTypeTemplate` (DataTypeTemplate.kt) | The enumeration of templates with everything each one defines, and `install`, which creates data types from them. |
| `NormalizationRule` (NormalizationRule.kt) | The fixed list of normalization rules and what each does to a value. |
| `DataLabel` (DataLabel.kt) | A label, its optional `icon`, and the template it came from, if any. |
| `DataLabelTemplate` (DataLabelTemplate.kt) | The enumeration of label templates with the recognizers of each, and `install`, which creates labels from them. |
| `SensitivityLevel` (SensitivityLevel.kt) | A level: its rank, optional filter, what happens when auditing fails, how long its audit history is kept, and the background colors a screen shows it with. |
| `SensitivityFilter`, `FilterLogic`, `SetMatch` (SensitivityFilter.kt) | A monotonic tree of `ALL`/`ANY` groups and data-type, label, and category leaves stored as JSONB on a level. |
| `ClassifiedData`, `FieldClassification`, `LabelClassification` (ClassifiedData.kt) | The classification of one piece of data, without its values. |
| `ClassificationSource` (ClassificationSource.kt) | Whether a person or a classifier stated a classification, and when. |
| `DataClassifier` (DataClassifier.kt) | The contract for anything that examines values and returns their classification. |
| `SensitivityPolicy`, `SensitivityDecision` (SensitivityPolicy.kt) | Decides which level applies to a set of data types and labels, which leaves matched, and whether a counterparty may receive data at a level. |
| `CounterpartyRating` (CounterpartyRating.kt) | The strictest level one counterparty may receive. |
| `PolicyTable`, `PolicyChanges`, `PolicyVersion` (PolicyTable.kt) | The base class of every definition table, where the application names the recorder of policy changes, and the counter each change advances. |
| `AuditFailureMode` (AuditFailureMode.kt) | The two choices for an operation whose audit entry cannot be held: block or proceed. `strictness` orders them, so an operation over several levels uses the strictest. |
| `ClassificationResources` (ClassificationResources.kt) | The resource types the definitions have in audit history. |
| `ClassificationSchema` (ClassificationSchema.kt) | The package's tables and the migration that creates them. |

## Database tables

| Table name | Code | Description |
| --- | --- | --- |
| `data_types` | DataType.kt | One row per data type. Names are unique without regard to case, and at most one row points at each template (`template_id`). |
| `data_labels` | DataLabel.kt | One row per label. Names are unique without regard to case, and at most one row points at each template (`template_id`). |
| `sensitivity_levels` | SensitivityLevel.kt | One row per level, with its optional `filter` JSONB column. Ranks are unique, at most one row is the fallback, and both background colors must be `#RRGGBB`. |
| `sensitivity_level_data_types` | SensitivityLevel.kt | Data types referenced by a level's filter, kept in sync to enforce `ON DELETE RESTRICT` on `data_types`. |
| `sensitivity_level_labels` | SensitivityLevel.kt | Labels referenced by a level's filter, kept in sync to enforce `ON DELETE RESTRICT` on `data_labels`. |
| `counterparty_ratings` | CounterpartyRating.kt | One row per rated counterparty, pointing at its level. |
| `classification_policy_version` | PolicyTable.kt | One row holding the current policy version. |

## Architecture

### How a level is chosen

`SensitivityPolicy.evaluate` takes the data types and labels present in some data and returns a `SensitivityDecision`
holding the chosen level, the filter leaves that matched, and whether a fallback was used. `levelFor` returns the
level alone.

```mermaid
flowchart TD
    A[Data types and labels present] --> B{Does any level's filter match?}
    B -- yes --> C[Strictest level whose filter matched]
    B -- no --> D{Is a fallback level chosen?}
    D -- yes --> E[The fallback level]
    D -- no --> F[The strictest level defined]
```

- Filters are monotonic: they combine data-type, label, and category leaves with `ALL` and `ANY` groups (up to four
  nested groups) and never negate a condition. Adding a data type or label can never lower the chosen level.
- Each leaf checks whether `ANY` or `ALL` of its listed data types, labels, or categories are present. Category
  leaves match any data type in those categories, including data types added after the filter was saved.
- A higher `rank` is stricter. Ranks are unique, so two levels never tie.
- With no fallback chosen, unmatched data gets the strictest level. Data nobody has classified is not treated as
  harmless.

### Every change is recorded and versioned

Each definition table extends `PolicyTable`, which is a recorded table (see `org.tekfive.chalk.resource`). A row
cannot be created, updated, or deleted without naming the actor, and a recorder of policy changes must be named
first.

```kotlin
val ssn = DataType.create(DataType("SSN", null, searchable = true, NormalizationRule.DIGITS), actor)
restricted.filter = SensitivityFilter.dataType(ssn.id)
SensitivityLevel.update(restricted, actor)
```

- **The application names the recorder.** `PolicyChanges.recordWith` takes a `ChangeRecorder`. With the audit
  ledger, `ChangeAudit.start` names one that writes to the change chain and `ChangeAudit.stop` removes it. Another
  application writes its own, for example one that stores each change in its own audit table.
- **No recorder, no change.** While none is named, a write to a definition table throws and stores nothing. The
  package offers no recorder that discards changes, because a policy that can change without a record cannot
  explain a past decision.
- Each recorded change advances the policy version by one, in the same transaction as the change.
- The change carries the version it produced. A level's filter serializes deterministically (with sorted IDs and
  category names) so change diffs stay stable.
- `SensitivityPolicy.version` is the version the policy was read at. The data audit writes it on every entry, so
  the definitions behind a past decision can be read back from the change chain.
- `SensitivityPolicy.load` reads the version first and holds off policy changes until its transaction ends, so
  the definitions it reads all belong to that version.

### Counterparty ratings

A counterparty is anything data is sent to. It is named by a resource type and an ID, like every other resource
in audit history.

- A counterparty may receive data whose level is no stricter than its rating.
- A counterparty with no rating may receive nothing.
- A rating's history is kept under the counterparty, not under the rating row. A rating that is removed and given
  again continues the same history.

### A policy is a snapshot

`SensitivityPolicy.load()` reads all levels, data-type categories, and counterparty ratings once. The policy does not
see later changes, so a caller that must act on current definitions loads a new one.

### Definitions that are in use cannot be deleted

Creating or updating a `SensitivityLevel` synchronizes the data types and labels referenced by its filter into
`sensitivity_level_data_types` and `sensitivity_level_labels`. Foreign keys reject filters that point at unknown IDs
and stop a data type or label from being deleted while a level's filter refers to it. A filter that lost a required
data type could stop matching, and data would fall to a less strict level without anyone deciding it should.

### Templates

`DataTypeTemplate` is an enumeration of 159 ready-made data types. Each entry has the name, description,
category, searchable setting and normalization rule a data type starts with, and the context terms, counter terms
and recognizers a classification pipeline uses to find it.

- **Nothing is added automatically.** `DataTypeTemplate.install` creates a `DataType` row for each entry it is
  given and stores the entry on the row. Installing again creates nothing new.
- **An installed data type is an ordinary one.** An administrator may rename it or change its description. The
  row still points at its template.
- **A data type without a template** is one an administrator defined directly. It has no recognizers, so only a
  person can state it. Its category is `OTHER` until an administrator gives it one.
- **Ids are permanent.** The database stores an entry's id, so an id is never reused or changed.

The entries are listed in seven groups, each under a comment.

| Group | Templates | Contents |
| --- | --- | --- |
| Found in any kind of system | 15 | Contact details, network addresses, payment data, dates, names, places |
| Issued in the United States | 8 | SSN, ITIN, passport, driver license, bank and routing numbers, MBI, NPI |
| Issued by other countries | 56 | Identifiers issued by other countries |
| Identifiers and demographic details of a person | 16 | Patient, account, device and vehicle identifiers |
| Clinical | 39 | Clinical content, clinical codes, and health data that needs extra care |
| Secrets and other data | 11 | Keys and tokens, medical record number |
| Catch-alls | 14 | One per broad kind of data, for data nothing more specific covers |

- 63 templates have a recognizer that reads the value. 25 more are recognized by field name only. The other 71,
  which include every identifier of another country except the UK NHS number, have no recognizer.
- A template is searchable when it identifies a person directly or its normalization rule is digits, identifier,
  email, or phone. Face images, biometric identifiers, and the direct identity catch-all are not searchable.
- Each entry holds its whole definition, so the file is long. An enumeration's entries cannot be divided between
  files.

### Classified data

The definitions above say what data types and levels exist. `ClassifiedData` says which of them apply to one piece
of data. It lists statements of the form "the value at this path is this data type", each with its source.

- **Two sources.** A person states a classification (`Manual`), or a classifier finds one (`Detected`, with the
  classifier version, the detector that matched, and a score).
- **Statements are only added.** `merge` joins a person's statements and a classifier's. Neither can remove what
  the other stated, and both are kept when they agree.
- **Incomplete means strictest.** When a classifier could not examine everything, `isComplete` is false and
  `level` returns the strictest level, because a data type may be missing.
- **No values.** Classified data holds paths and data type IDs only.

`DataClassifier` is the plug-in point for anything that classifies values. The `pipeline` subpackage implements it
by running the templates' recognizers and by asking language models. The `recognizer` subpackage describes what a
recognizer is. The `model` subpackage runs the language models in Python worker processes.

### Settings the audit history reads

Two settings on a level and three on a data type belong to auditing but live here, beside the definitions an
administrator edits:

- `SensitivityLevel.failureMode`: whether an operation is refused or goes on when its audit entry cannot be held.
- `SensitivityLevel.retentionDays`: the least time audit history is kept. Null keeps it indefinitely.
- `DataType.searchable`: whether the audit history keeps a keyed fingerprint of each value so an investigator can
  search by it.
- `DataType.normalizationRule`: the standard form a value is put in before it is fingerprinted. It is set when the
  data type is created and cannot be changed afterward.
- `DataType.subjectReference`: whether a value of this type may be named as the reference to what data is about,
  such as a medical record number. The audit history then keeps the value itself, encrypted, so an administrator
  sets it only for an ID that means little outside the system it came from. Nothing in the code decides which
  data types or levels may have it.

### How long data may pass through

`SensitivityLevel.transientMaxAgeHours` is the longest data at a level may be kept while it is only passing
through, such as between the steps of a workflow run. `SensitivityLevel.transientDeadline` turns it into a time.
A store that holds data in passing takes that time as a deadline and enforces it. This library has no such store;
the application supplies it.

Null sets no limit for the level. The limit of the store holding the data, such as `STREAM_MAX_AGE_HOURS`, then
applies. This package does not apply the limit itself: the code that moves the data picks the level and passes the
deadline on.

### Normalization rules

A fingerprint matches only when the bytes match, so `900-12-3456` and `900123456` must be reduced to the same text
first. `NormalizationRule` is a fixed list in code, and each data type names one.

| Rule | Standard form |
| --- | --- |
| Exact | The value as written |
| Name | Lowercase, without accents, with runs of spaces reduced to one |
| Date | `YYYY-MM-DD`. A date with a time is moved to UTC first |
| Digits | The digits only |
| Phone number | The digits only, without a leading 1 on an 11-digit number |
| Identifier | Letters and digits only, in uppercase |
| Code | Uppercase, without spaces or periods. Hyphens are kept |
| Email address | Lowercase, without surrounding spaces |
| Date and time | A moment in UTC. The value must state its offset |
| ZIP code | The first five digits |

A rule returns null for a value it cannot put in a standard form, such as a ZIP code with four digits.

What a rule returns must never change, because fingerprints already stored under it would stop matching. A changed
rule is added as a new entry with a new id.

### Categories

`DataCategory` groups data types by what they are, so an application can handle a kind of data without listing
every data type. A check such as "does this document hold anything that identifies a person" reads the category.

| Category | Templates | Category | Templates |
| --- | --- | --- | --- |
| Direct identity | 61 | Technical | 3 |
| Clinical | 40 | Other | 3 |
| Financial | 17 | Data classification | 1 |
| Indirect identity | 12 | Legal | 1 |
| Secret | 9 | Security | 1 |
| Demographic | 8 | Operational | 1 |
| Intellectual property | 1 | Telemetry | 1 |

- A category says what data is. It does not say how carefully to handle it. Levels and their filters decide that.
- The categories are fixed in code. A data type has exactly one.
- Data classification, legal, security, operational, telemetry, and intellectual property each hold only their
  catch-all template today. A marking such as a CUI banner is a label, not a data type.

### Label templates

A label says how a whole item must be handled, whatever data types it holds. `DataLabelTemplate` is an enumeration
of ready-made labels, each with the recognizers that find its marking on a document.

| Template | What states it |
| --- | --- |
| CUI | A banner (`CUI`, `CUI//SP-CTI//NOFORN`, `CONTROLLED//...`), a designation block (`Controlled by:`, `CUI Category:`), or a portion mark (`(CUI)`) |
| Classified | A banner (`SECRET//NOFORN`, `TOP SECRET`), or a classification authority block (`Classified By:`) |
| Limited Distribution | Distribution statement B to F, or its wording |
| Export Controlled | The Arms Export Control Act warning, a destination control statement, or "ITAR controlled" |
| Proprietary | A proposal legend, a data rights legend title, or a banner such as `PROPRIETARY` or `CONFIDENTIAL` |
| Legacy Marking | `FOUO`, `FOR OFFICIAL USE ONLY`, `UNCLASSIFIED//SBU`, and the like |

- **Installing works as it does for data types.** `DataLabelTemplate.install` creates a `DataLabel` row for each
  entry it is given, once. An administrator may rename the label.
- **A label without a template** has no recognizers, so only a person states it.
- **A marking counts where a document states its handling.** A banner is read in page headers and footers, the
  opening of the document, file properties, and unstructured text. The same line in body text, a table cell, or
  a field is content. It is reported as a mention and does not state the label.
- **A banner is a whole line in capitals.** A sentence that names CUI is not a marking.
- **Both conventions are read.** A DoD banner is a bare `CUI` with the categories in the designation block. A
  National Archives banner carries the categories. `SECRET//CUI//SP-CTI` states both Classified and CUI.
- **`CONFIDENTIAL` alone states Proprietary, not Classified.** Businesses print the word on their own documents.
  With a control after it, or with a classification authority block, it states Classified.
- **A legacy marking is its own label.** FOUO no longer says information is protected, so the label asks for a
  person's review. An administrator decides with a level filter which level it puts a document at.
- **Filters decide the level.** A label only says the marking is there. A level's `SensitivityFilter` says what
  level a label calls for.

The `pipeline` package describes how markings are found and reported.

### Creating the tables

`ClassificationSchema.install` runs the package's migrations under the `classification` namespace. The first
migration creates the PostgreSQL `citext` extension, which the case-insensitive name columns need.

## TODO

- [ ] Recognizers for the identifiers of other countries.
- [ ] A recognizer for phone numbers outside the US and Canada.
