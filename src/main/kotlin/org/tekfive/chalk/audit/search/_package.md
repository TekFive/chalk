# org.tekfive.chalk.audit.search

This package answers an investigator's questions from the audit chains: who changed something, who saw a piece of
data, where it went, and which events happened. Every search is itself recorded before any result is returned.

## Terms

| Term | Meaning |
| --- | --- |
| Searcher | The resource running the search. It becomes the actor of the search's own entry. |
| Starting point | What the investigator knows: a value, a record, a resource, an actor, a context, a counterparty, or a holder. |
| Narrowing | An optional limit on a search: a time range, some event types, or one decision. It also carries the position a cut-off search continues from. |
| Position | Where a search stopped: the last sequence number it read from each chain. |
| Trace | Some records, the records linked to them, and everything recorded about all of them. |
| Link | A connection from one record to another: derived from it, or output of a step that received its fields. It is certain when it says which rows came from which, and possible when it does not. |
| Distribution | Which fields of a record went to which counterparty. |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `AuditSearch` (AuditSearch.kt) | One method per starting point. Records each search, then reads the chains. |
| `SearchNarrowing`, `SearchPosition` (SearchResult.kt) | The optional limits on a search, and where a cut-off search continues from. |
| `SearchLimits` (SearchLimits.kt) | How many entries one result holds and how many records one trace holds. |
| `SearchResult`, `FoundEntry` (SearchResult.kt) | The entries a search found, and what is known about each. |
| `RecordTrace`, `ValueSearchResult` (SearchResult.kt) | The result of tracing records, and of tracing a value. |
| `Distribution`, `Delivery` (SearchResult.kt) | Where a record's fields were sent. |
| `SubjectReportRequest`, `SubjectReport` (SubjectReport.kt) | Which operations to count, and whose data they covered. |
| `SubjectReferences` (SubjectReferences.kt) | Opens the references of subject numbers, and finds the subject numbers of references. Records each call. |
| `EventSearch`, `AttributeSearchResult` (EventSearch.kt) | Searches of the events chain, each recorded on that chain. |

This package has no tables. It reads the chains and the tracking tables of the `data` package.

## Architecture

### Starting points

| Method | Start from | Returns | Reads |
| --- | --- | --- | --- |
| `byValue` | A data type and a value | Every row that held it, the rows made from those in other records, and the entries that covered them | Fingerprints, then the data chain |
| `aboutRecord` | A record, and optionally some of its rows | The record or rows, what was made from them, and the entries that covered them | The data chain |
| `distributionOf` | A record | Which of its fields each counterparty received | Disclosed entries |
| `subjectsOf` | Kinds of operation, and who or what was involved | How many subjects the operations covered, certain and possible | The data chain, then the subject lists |
| `changesTo` | A resource | Its changes: who, when, and values before and after | The change chain |
| `definitionAt` | A resource and a policy version | The last change to it at or before that version | The change chain |
| `byActor` | An actor | Everything the actor did | Every chain |
| `byContext` | A context, such as a workflow run | Everything done under it | Every chain |
| `byCounterparty` | A counterparty | Everything sent or refused to it, and every change to its rating | Both chains |
| `heldBy` | A holder and a time | The fields it had at that time | Acquired, released, and derived entries |

Passing a `SearchNarrowing` with decision `DENIED` lists refused attempts.

`byActor` and `byContext` read the change and data chains, and the events chain too when `AuditSearch` is given
one.

### Searching events

`EventSearch` reads only the events chain and records each search on it, so an application that tracks no data
can still search its events.

| Method | Start from | Returns |
| --- | --- | --- |
| `byKind` | An event kind | Every event of that kind |
| `about` | A resource | Every event done to it, such as each sign-in attempt that named an account |
| `byActor` | An actor | Every event the actor caused |
| `byAttribute` | An attribute name and a value | Every event recorded with that value, whatever its kind |
| `missing` | Nothing | Every gap marker and pruning: where the events history is known to be incomplete |

- A result holds events only, unless the narrowing names other event types. Narrow to `SEARCHED` to list the
  searches themselves.
- `byAttribute` reports the key versions it tried and the versions that are retired, as `byValue` does.

### Tracing a value

A value is found where it was the whole value of a field, and inside longer text where the application gave the
values a classifier found there. The data package says how.

```mermaid
flowchart TD
    A[Data type and value] --> B[Fingerprint the value under every key version in the keyset]
    B --> C[Hold a Searched entry that keeps the fingerprints, not the value]
    C --> D[Find the rows with a matching fingerprint]
    D --> G[Follow the links, carrying the rows through each row map]
    G --> E[Find the entries that touched the records reached]
    E --> F[Read those entries from the data chain]
    F --> H[Keep the entries whose operation covered a reached row]
```

- Two matching records mean the same value arrived twice. Nothing else connects them.
- A record still matches after the value was replaced or removed from it. `matches` gives when each field held
  the value, so a reader can tell what happened to the record after the value was gone.
- For a batch, each match names the row that held the value. One value in three rows gives three matches.
- A row that was brought in with a subject is found through the subject. The value leads to every subject that
  has had it, and from there to every row about that subject, in every record that has a field of the data type.
- A subject can have had two values of one data type, such as a number that was corrected. Both lead to the same
  rows, and `isValueCertain` is false on those matches: the row held one of the values, and nothing says which.
- Finding a subject's rows reads the packed subject lists of the records that could hold it. It takes longer the
  more data has been brought in, because nothing indexes a subject's records.
- `keyVersionsSearched` names the key versions tried. `retiredKeyVersions` names versions that fingerprints of
  this data type were stored under and that are no longer in the keyset. When it is not empty, an empty result
  does not mean the value was never present.

### From a record to one of its fields

A trace returns every entry about its records. `SearchResult.about(recordId, path)` picks out the entries that
name one field, such as everything that happened to a record's birthdate. This is how an investigator moves from
a direct identifier to the fields that arrived with it. It reads the result already returned, so it is not a new
search.

`RecordTrace.lineage` lists every link from a field to a field made from it, including fields of the same record.
Following it from a birthdate leads to the birth year made from it, and `about` then shows where that went.

### Whose data an operation covered

`subjectsOf` answers the question from the other side: not "what happened to this person's data" but "whose data
did this happen to", such as everyone whose birthdate was sent to one system in a month.

```mermaid
flowchart TD
    A[Record the search on the data chain] --> B[Read every matching operation]
    B --> C[Collect the rows each one covered, by record]
    C --> D[Follow the links back to the rows they were made from]
    D --> E[Read the subject number of each row where the data was brought in]
    E --> F[Count the subjects, certain and possible]
```

| The request names | It counts |
| --- | --- |
| Event types, such as disclosed or accessed | Operations of those types. At least one is required. |
| An actor, counterparty, holder, or context | Only operations that involved it |
| A data type | An operation only for the records in which it touched a field of that type |
| A time range | Only operations in it |

- **It counts subjects and reads no reference.** `CoveredSubjects` gives subject numbers by subject kind. Turning
  a number into a reference such as a medical record number is a separate call, described below.
- **Certain and possible are kept apart.** A subject is possible when a link on the way back did not say which
  rows came from which, such as a total made from a whole batch. A subject that is certain one way is not also
  listed as possible.
- **Rows with no subject are counted.** `rowsWithoutSubject` is how many certainly covered rows are about no
  known subject, because their data was brought in without a subject definition. When it is not zero, the
  report is not complete.
- **A refused operation is not counted.** A send is counted when it was delivered. A send with no recorded
  outcome is counted too and listed in `unknownOutcomeEntryIds`, because the data may have left.
- **An operation whose detail was removed cannot be followed.** `entriesWithoutDetail` counts them. Their
  subjects are missing from the report.
- **Gap markers in the time range are returned** in `gaps`, because each stands for operations that were not
  recorded.
- **It reads every matching operation,** however many there are. A report that stopped at a limit would leave
  people out. The walk back holds at most `AUDIT_SEARCH_MAX_RECORDS` records beyond the ones the operations
  named, and `isLimitReached` says when that was not enough.
- **The data type narrows by field, not by what a field was made from.** A report on birthdates counts a send of a
  birth year only when the birth year field is itself classified as a birthdate.

### From subject numbers to references, and back

`SubjectReferences` is a separate class so that only code given the reference key can open a reference.
`AuditSearch` never has that key.

| Method | Takes | Returns | Opens a stored reference | Entry |
| --- | --- | --- | --- | --- |
| `read` | Subject numbers | Each subject's kind, system, data type, and reference | Yes | `Reference read`, action `reference.read` |
| `find` | A subject kind, a system, a data type, and references | The subject number of each reference, or null | No, it compares fingerprints | `Searched`, action `search.references` |

- **To list who is in a report,** pass the report's subject numbers to `read`.
- **To check a list of people against a report,** pass their references to `find` and each number to
  `CoveredSubjects.matchOf`, which says certain, possible, or neither. No reference is opened, so prefer this
  when the question is about known people.
- **Each call is recorded before it returns.** The entry names the actor, the subjects by number, the reason
  given, and the context. It holds no reference. `SubjectReferences.numbersIn` reads the numbers back from an
  entry.
- **The class decides nothing about who may call it.** There is no approval, no time limit, and no required
  reason. The application checks its own rules first and passes the approval or request as the context.
- **Export is the application's.** `read` returns plain objects.
- **One call names at most `AUDIT_REFERENCE_MAX_SUBJECTS` subjects,** so one entry stays small. A longer list
  takes several calls, each recorded.
- **`find` records after it looks up,** so the entry can name the subjects found. Nothing is returned when the
  entry cannot be held.

### Linked records

| Link kind | Meaning | Certain | Followed by |
| --- | --- | --- | --- |
| Same rows | The record's fields were made from fields of the other record, row for row. | Yes | Traces and distributions |
| Filtered | The record holds some of the other record's rows, and which ones is recorded. | Yes | Traces and distributions |
| Row parents | Each row was made from one recorded row of the other record, or from none. | Yes | Traces and distributions |
| Combined | The record's fields were made from fields of the other record, and nothing says from which rows. | No | Traces and distributions |
| Step output | The record came out of a step that had received fields of the other record. Nothing says what it holds of them. | No | Traces only |

`RecordLink.isCertain` says whether a link names rows.

### Following rows

A trace starts from rows: the rows that held the searched-for value, the rows passed to `aboutRecord`, or every
row of a record. It carries them over each link, and `RecordTrace.rows` gives the rows of each record it reached.

| Link on the way | What reaches the record it leads to |
| --- | --- |
| Same rows, filtered, row parents | The rows its row map says were made from the reached rows. Certain stays certain. |
| Filtered, and the filter dropped the rows | Nothing. The record is left out, with everything done to it. |
| Combined, step output | Every row of the record, as possible |

- **Possible stays possible.** A row reached through a link with no row map is possible, and so is every row made
  from it afterward, even over links that do name rows.
- **A record reached two ways** has a row as certain when either way is certain.
- **An entry is in the result when its operation covered a reached row.** An operation that named no rows covers
  every row. A view of another page of the same batch is left out.
- **`SearchResult.possibleEntryIds` lists the entries that are only possibly about what was searched for.** Show
  them apart from the others. An entry whose detail was removed at the end of its retention is among them,
  because nothing says which rows it covered.
- **A page can hold fewer entries than the limit** and still have a next page, because entries are left out
  after the page is read.
- **A match through a subject is about the person, not the value.** Its row is followed as certain. Whether that
  row held the searched-for value or another value of the same subject is what `isValueCertain` says.

`distributionOf` does not follow rows yet. It lists every send of the record and of the records made from it.

A search follows links until none are left, however many steps that takes. One trace holds at most
`AUDIT_SEARCH_MAX_RECORDS` records, counting the records searched for. When more are linked,
`RecordTrace.isLinkLimitReached` and `Distribution.isLinkLimitReached` are true, and the records left out, with
everything done to them, are missing from the result.

### Distribution

`distributionOf` lists each delivery of a record's fields with its counterparty. It also covers records derived
from the record, so a field sent from a copy is counted. `fieldsByCounterparty` adds up what each counterparty
received. It reads every send, however many there are, because a list that stopped early would leave a
counterparty out without saying so.

A send that was started and has no recorded outcome is listed with `isOutcomeKnown` false. Assume it was
delivered.

### What a holder had

`heldBy` replays the holder's history up to a time:

- an Acquired entry adds its fields,
- a Derived entry under the holder's own context adds the fields it made,
- a Released entry removes its fields, or everything of a record when the record was released as a whole.

An entry that names rows adds or removes those rows only. A holder that received a batch and released ten of its
rows still has the others, and the answer says which: a touched field in the result names rows when the holder has
only some rows of the record.

### Rows an operation named

An entry in a result carries the rows its operation covered, read with `TrackedData.subjects`. A `Delivery` lists
the rows that were sent in `rows`, for each record the send named rows of. A search by value does not use them
yet: it returns every entry about a matched record, including a view of other rows.

### The rules behind an entry

Every data entry carries the policy version in force when it was written. `definitionAt` returns the last change
to a definition at or before a version, which shows the definition as it stood. For a counterparty's rating, pass
`CounterpartyRating.resourceOf(counterparty)`.

### What a found entry says about itself

| Member | Meaning |
| --- | --- |
| `chain` | The chain the entry was read from. |
| `writtenAt` | When the chain stored it. |
| `isLate` | True when it was stored more than `AUDIT_SEARCH_LATE_SECONDS` after its event, for example because its chain was unreachable. |
| `SearchResult.unknownOutcomeEntryIds` | The entries that started a disclosure with no recorded outcome. |
| `SearchResult.basis` | The latest checkpoint when the search ran. `isCovered` says whether an entry is at or before it. |
| `RecordTrace.prunings` | Every `Pruned` entry on the data chain. When there are any, older detail may be missing. |

A search does not verify the chains. `basis` names the checkpoint a reader can check the entries against with
`AuditVerifier`. Pass a `CheckpointStore` to `AuditSearch` to get it.

### Every search is recorded

Each method holds a `Searched` entry on the data chain before it reads anything. If the entry cannot be held, the
search throws `AuditUnavailableException` and returns nothing. This does not depend on a sensitivity level: a
search can reach any data, so it is always refused when it cannot be recorded.

### What a search can see

- Only entries the relay has already written to a chain. An entry still waiting in a stage is not found.
- No values from the data. Results name records, paths, and data types. Change entries do hold before and after
  values, because that is what the change chain records.

### Result limits and paging

A search returns at most `AUDIT_SEARCH_MAX_RESULTS` entries from each chain. When there were more, `isTruncated` is
true and `next` holds the position the search stopped at. Run the same search again with that position as
`SearchNarrowing.after` to read what follows, and repeat until a result has no `next`.

```mermaid
flowchart LR
    A[Search] --> B{next?}
    B -- yes --> C[Same search, after = next]
    C --> B
    B -- no --> D[Everything was read]
```

- Each page is a search of its own and is recorded, with the position it started from.
- Pages follow the order entries were stored in their chain. Entries within a page are ordered by when their
  events happened. An entry stored late comes on a later page, so paging to the end never skips it.
- An entry stored while a search is being paged is returned on a later page.
- A trace returns its records, links, and matches again on every page. Only the entries move forward.

A trace picks each page from `data_entry_subjects`, which holds the kind, decision, and time of every entry about
a record. The narrowing is applied there, before the limit, so a search for a few sends among many views reads
only the sends.

`distributionOf` pages through every send itself. `heldBy` needs the holder's whole history to be right, so it
throws when that history is longer than one result. `definitionAt` reads only the last matching change, however
many changes the resource has had.

## TODO

- `heldBy` reads one result and does not page.
- `distributionOf` does not follow rows. It cannot yet say where one row of a batch was sent.
- Nothing indexes which subjects a `Reference read` entry names. "Who read this person's reference" reads
  every such entry.
- A subject report cannot be narrowed to data made from a data type, such as birth years made from birthdates.
- A subject report holds every covered record's rows in memory while it runs.
- A trace does not use when a row held the value. An operation after the value was removed from the row is still
  listed.
- A search by value does not yet return the records about a subject that have no field of the data type searched
  for, such as a lab feed that carries the record number and no Social Security number.
- The matches of a search by value are not paged. A subject loaded every night for years gives one match a night.
- `EventSearch.byAttribute` passes every matching entry ID in one query, so it cannot find a value recorded more
  times than the database driver allows in a list.

## FAQs

**Why does a search for a value that matches nothing still leave an entry?**
The attempt is what needs recording. Someone testing values against the history is worth seeing whether or not
they find one.
