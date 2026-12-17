# org.tekfive.chalk.classification.pipeline

This package finds sensitive data by looking at it. It examines content, whether the fields of a record or the
parts of a document, and states which data types it holds, so data does not have to be classified by hand. A
pipeline does this in stages. A stage either runs the recognizers of the data type templates defined in the parent
package, or asks a language model through the `model` package.

## Terms

| Term | Meaning | Example |
| --- | --- | --- |
| Context term | A word that makes a match more likely when it is nearby. | "ssn" before nine digits |
| Counter term | A word that rules a match out when it is nearby. | "version" before four numbers with periods between them |
| Pipeline | A named classification pipeline holding identity and metadata. | Intake |
| Stage | One way a version looks for some data types, and the score a match must reach. | Identifiers at 0.5 |
| Stage kind | How a stage looks: with recognizers, by asking a model, or for markings. | Model |
| Version | One version of a pipeline in draft, published, or archived status. Owns its context settings and stages; once published it never changes. | Version 3 of Intake |
| Version status | Where a version sits in its lifecycle: `DRAFT`, `PUBLISHED`, or `ARCHIVED`. | Published |
| Digest | The SHA-256 of a version's stored definition. It names the version in a classification's source. | |
| Part | One piece of content with its path, its kind, and for a document its page. | The header of page 3 |
| Examination | One run over content that arrives a few parts at a time. | A 900-page document read page by page |
| Piece | A stretch of a part's text that is examined at once. | The first 100,000 characters of a long note |
| Coverage | How much of the content was examined, and which parts were not. | 2 of 400 parts had a gap |
| Gap | A part that was not fully examined, and why. | A model failed on `p12.b3` |
| Findings cache | Where the findings of a part are kept so the same content is not examined twice. | |
| Sampled column | A table column decided from some of its cells. | 200 of 40,000 cells of `city` |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `ClassificationPipeline` (ClassificationPipeline.kt) | A pipeline's identity and metadata: name, description, optional `icon`, and whether it is the default pipeline (`findDefault`, `setDefault`). |
| `PipelineStage`, `PipelineStageDataTypes` (PipelineStage.kt) | A stage belonging to a `PipelineVersion`, its kind, its model, and the data types it lists (`define`, `updateStage`, `remove`, `findByVersion`). |
| `StageKind` (StageKind.kt) | The three kinds of stage. |
| `PipelineDefinition`, `StageDefinition`, `StageDataType`, `StageLabel`, `StageModel`, `StageModelLabel` (PipelineDefinition.kt) | The frozen form of a version that a published or archived version stores. |
| `PipelineVersion` (PipelineVersion.kt), `PipelineVersionStatus` (PipelineVersionStatus.kt) | A version's context settings, lifecycle (`DRAFT`, `PUBLISHED`, `ARCHIVED`), draft creation/cloning/editing/discarding, publishing, archiving, and lookup by digest. |
| `PipelineClassifier` (PipelineClassifier.kt) | Runs the stages of a version over content. Implements `DataClassifier`. |
| `ContentPart` (ContentPart.kt) | One piece of content to examine. |
| `Examination` (Examination.kt) | Takes parts a few at a time and keeps what was found in them. |
| `PartExaminer`, `ExaminedPart`, `Piece` (PartExaminer.kt) | Runs a stage's recognizers over one part. |
| `PartFindings`, `FoundPlace`, `FoundName`, `FoundMarking` (PartFindings.kt) | What the stages found in one part, as positions. |
| `MarkingLine` (MarkingLine.kt) | One line of text as a marking pattern reads it. |
| `TableContent`, `TableColumn`, `TableInspection`, `ColumnInspection`, `ColumnFinding` (TableInspection.kt) | A table to examine, and what each of its columns holds. |
| `TableExaminer` (TableExaminer.kt) | Chooses the cells of each column to examine and counts what is found in them, and in how many cells a data type is the whole value. |
| `FindingsCache` (FindingsCache.kt) | The base class of a cache of part findings: the key, the seal, and what a store must do. |
| `MemoryFindingsCache` (MemoryFindingsCache.kt) | A cache in memory that keeps the entries used most recently. |
| `StoredFindingsCache`, `CachedFindings` (StoredFindingsCache.kt) | A cache in the database, and its table. |
| `FoundValueReceiver` (FoundValueReceiver.kt) | Receives the text of each value a pattern finds, while its part is examined. |
| `Inspection`, `FieldFinding`, `FoundSpan`, `LabelFinding`, `MarkingPlace`, `Coverage`, `CoverageGap`, `GapReason` (Inspection.kt) | A classification together with where every data type and marking was found, how many times, and how much of the content was examined. |
| `CompiledPipeline` (CompiledPipeline.kt) | A definition with its expressions compiled and checked. |
| `BoundedText`, `RegexBudget` (BoundedText.kt) | Stop an expression that reads too much or runs too long. |
| `PipelineSchema` (PipelineSchema.kt) | The package's tables and the migration that creates them. |

## Database tables

| Table name | Code | Description |
| --- | --- | --- |
| `classification_pipelines` | ClassificationPipeline.kt | One row per pipeline: name (unique without regard to case), description, optional `icon`, and `default_pipeline` (at most one row true). |
| `classification_pipeline_versions` | PipelineVersion.kt | One row per version: its number, status, context settings, frozen digest and definition (set on publish), and published/archived timestamps. At most one draft and one published version per pipeline. |
| `classification_pipeline_stages` | PipelineStage.kt | One row per stage of a version. Positions are unique within a version. A stage names a model exactly when its kind is model. |
| `classification_pipeline_stage_data_types` | PipelineStage.kt | The data types a stage lists. No rows means every data type the stage can look for. |
| `classification_cached_findings` | StoredFindingsCache.kt | One row per part whose findings are kept: a keyed digest of its content, the version's digest, the sealed findings, and when it was examined. |

## Architecture

### Three kinds of stage

| Kind | How it looks | What it can find |
| --- | --- | --- |
| Recognizers | Runs patterns, deny lists, and field-name rules in the application itself. | Data with a recognizable shape, such as a card number, or a telling field name |
| Model | Sends the values to one language model and reads back labeled spans. | Data that has no shape, such as a name or a diagnosis in a sentence |
| Markings | Runs the recognizers of the labels made from templates. | A document's own statement of how it must be handled, such as a CUI banner |

- A recognizer or model stage lists the data types it looks for. With none listed it looks for every data type it
  can: each one that has a template for a recognizer stage, each one the model knows for a model stage.
- A markings stage looks for every label made from a template. It states labels and no data types.
- Stages run in order of position and every stage sees every value. A later stage does not depend on an earlier
  one, so the order does not change the result.
- A pipeline can hold several stages of either kind, each with its own threshold.

### What is in code and what is in the database

| In code | In the database |
| --- | --- |
| Templates, recognizers, patterns, validators, the list of models and what their labels mean | Data types, pipelines, stages, published versions |

Recognizers cannot be edited in the database. An expression that takes very long on some input is a way to stop
the system, so expressions are written and reviewed as code.

### Version lifecycle and publishing

A `ClassificationPipeline` holds only identity and metadata. Every version owns its own context settings
(`contextWindow`, `contextBoost`, `contextFloor`) and `PipelineStage` rows. Classification never reads draft rows
or stage tables directly; it reads the frozen definition of a published or archived version.

```mermaid
stateDiagram-v2
    [*] --> DRAFT: createDraft or createDraftFrom
    DRAFT --> DRAFT: updateDraft, define/updateStage/remove stages
    DRAFT --> [*]: discardDraft
    DRAFT --> PUBLISHED: publish(version)
    PUBLISHED --> ARCHIVED: archive(version) or new draft published
```

```mermaid
flowchart LR
    A[Draft version: context settings and stages] --> C[publish]
    B[Templates and models in code] --> C
    G[Model manifest digest] --> C
    C --> D[Published version: frozen definition text and digest]
    D --> E[PipelineClassifier]
    E --> F[Classified data naming the digest]
```

- **Three statuses (`PipelineVersionStatus`).** Each version is `DRAFT`, `PUBLISHED`, or `ARCHIVED`. The database
  enforces at most one `DRAFT` and at most one `PUBLISHED` version per pipeline, valid context setting ranges, and
  snapshot/timestamp invariants: a draft has null `digest`, `definition`, `publishedAt`, and `archivedAt`; a
  published version has `digest`, `definition`, and `publishedAt` set with null `archivedAt`; an archived version
  has all four set.
- **Drafts.** `createDraft` creates a blank `DRAFT` with the next version number and optional context settings.
  `createDraftFrom` creates a `DRAFT` by copying context settings, stages, and stage data types from an existing
  version. While a version is `DRAFT`, `updateDraft` updates its context settings, `PipelineStage.define`,
  `updateStage`, and `remove` manage its stages, and `discardDraft` deletes the draft and its stages.
  `PipelineVersion.read` and `PipelineClassifier` refuse drafts, and `findByDigest` never returns them.
- **Publishing.** `publish(version)` freezes the draft's context settings, stages, data types, and recognizers into
  one JSON `definition` with its SHA-256 `digest`, validates every recognizer, archives any previously `PUBLISHED`
  version of the same pipeline, and promotes the draft to `PUBLISHED`.
- **Archiving.** `archive(version)` moves a `PUBLISHED` version to `ARCHIVED` and records `archivedAt`. Published
  and archived versions and their stages are immutable and cannot be modified or discarded. Both can be run by
  `PipelineClassifier` (published for active classification, archived for historical reproducibility) and looked up
  by `findByDigest`.
- **Queries.** `findByPipeline` lists all versions newest first, `findDraft` and `findPublished` return the single
  version in those states, `latest` returns the highest-numbered version across all statuses, and `findByDigest`
  returns the earliest published or archived version matching a digest.
- For a model stage, freezing copies the model's key, its threshold, and the labels of the data types that are
  installed, and records the digest of the worker's manifest, which names each model's exact revision.
- A published version therefore classifies the same way after a new draft is created and edited, and after a later
  release changes a template's recognizers. Creating and publishing a new draft picks up both kinds of change.
- Publishing fails when a stage lists a data type it cannot find (one without a template, or for a model stage one
  the model does not know), when a model stage has nothing installed to look for, when a markings stage has no
  template label installed, or when an expression does not compile.
- `PipelineVersion.read` checks the text against the digest and refuses a row that was changed outside version
  management.
- A pipeline that has versions cannot be deleted, because audit entries name those versions.

### How a value is classified

`PipelineClassifier.classify` takes values by path and runs each stage over them. Each value is examined as a
field of a record. A recognizer stage works like this for each value:

```mermaid
flowchart TD
    A[Pattern matches part of the value] --> B{Validator}
    B -- invalid --> X[Dropped]
    B -- valid --> C[Score becomes 1]
    B -- none or undecided --> D[Score stays the pattern's]
    C --> K{Counter term nearby?}
    D --> K
    K -- yes --> X
    K -- no --> E{Context term nearby?}
    E -- yes --> F[Score plus boost, at least the floor, at most 1]
    E -- no --> G[Score unchanged]
    F --> H{Reaches the stage threshold?}
    G --> H
    H -- yes --> I[Path is stated to be the data type]
    H -- no --> X
```

- **Three kinds of recognizer.** A pattern recognizer runs expressions over the value. A deny list looks for
  whole words or phrases. A field-name recognizer runs expressions over the field's name and the name of what
  holds it, and a match classifies the whole value whatever it contains.
- **The longer field-name match wins.** When the match of one data type lies inside a longer match of another,
  only the longer one is stated: `ip_address` is an IP address and not also an address. This is settled after
  every stage has run, so the two data types can be in different stages.
- **Context.** Context terms and counter terms are looked for in the words of the path and in the few words
  before the match. The pipeline sets how many words, the boost, and the floor. A counter term drops the match
  whatever its score. It does not affect a field-name match.
- **One statement per path and data type.** The highest-scoring match is kept, with the recognizer and pattern
  that produced it and the version's digest.
- **Data types are only added.** A value that matches two data types is stated to be both. Nothing here chooses
  between them, because stating too much leads to stricter handling and stating too little does not.
- **Blank values** are skipped.

### How a model stage classifies

```mermaid
flowchart TD
    A[Every value up to the length limit] --> B[One request to the stage's model]
    B --> C{Answer?}
    C -- none --> X[Result marked incomplete]
    C -- yes --> D{Label one the stage acts on?}
    D -- no --> Y[Ignored]
    D -- yes --> E{Score reaches the stage threshold?}
    E -- no --> Y
    E -- yes --> S{Text has the label's shape?}
    S -- no --> Y
    S -- yes --> F[Path is stated to be the label's data type]
```

- `PipelineClassifier` is given a `ModelProvider` when its version has a model stage. Without one it cannot be
  created. It also cannot be created when the provider runs a different manifest than the version recorded.
- A prompted model is sent the stage's labels. A fixed model is sent none and reports its own.
- The score is the model's. Context terms do not change it, because a model already reads the words around a match.
- An answer whose text cannot be what its label says is passed over: a person's name with digits in it, a date
  that is nine bare digits. The model package lists the shapes.
- A value the model failed on states nothing and marks the result incomplete. So does a model that gives no
  answer at all. What other stages found is kept.
- The source of a statement names the model and the label, for example `gliner/person`.

### Parts and kinds

A record's fields all look alike to a pipeline. A document's parts do not: a page header, a file property, and a
paragraph call for different recognizers. `inspect(parts)` takes `ContentPart`s that each name their kind.

```kotlin
val inspection = classifier.inspect(
    listOf(
        ContentPart("header", headerText, ContentKind.DOCUMENT_HEADER, page = 3),
        ContentPart("p3.b1", blockText, ContentKind.DOCUMENT_BODY, page = 3),
    ),
)
```

- **A recognizer runs only on the kinds it reads.** See the `recognizer` package for the kinds.
- **The path is the application's.** Statements and findings are by path, and a position counts from the start of
  its part, so a path should name one part. Parts that repeat on every page may share a path and name their page.
- **Long content is examined a few parts at a time.** `begin` returns an `Examination`. The application adds the
  parts of one page, lets them go, and adds the next. `classified` gives the result so far, and `finish` gives
  the whole inspection. Only findings are kept between calls, never text.

```mermaid
flowchart LR
    A[Application reads one page] --> B[examination.add of its parts]
    B --> C[Every stage runs over those parts]
    C --> D[Findings kept, text let go]
    D --> A
    D --> E[finish: classification and findings]
```

### Where the data is, and how much

`PipelineClassifier.inspect` classifies as `classify` does and also returns one `FieldFinding` for each path and
data type. An application uses it to show a reviewer where the data is, to redact it, or to treat one account
number differently from a thousand.

```kotlin
val inspection = classifier.inspect(mapOf("note" to text))
for (finding in inspection.findings) {
    // finding.count places hold finding.dataTypeId. finding.spans says where the first of them are.
}
```

- **Positions, never values.** A span is a start and an end in its part's text as the JVM counts it, end not
  included, with its score, what found it, and the part's page. A finding holds no part of the text.
- **A place is counted once.** Several patterns of one recognizer, or a recognizer and a model, often match the
  same place. `count` is the most places any one detector found. Overlapping spans are merged into the surer one.
- **Counts are complete, spans are capped.** At most `CLASSIFICATION_MAX_SPANS_PER_FINDING` spans are kept for
  one finding. Every match is still counted.
- **A field-name match has no position.** It says the whole value is the data type, so the finding has
  `isWholeValue` true. Its count is zero unless a pattern also matched inside the value.
- **A span's end is where validation passed.** For an IBAN, that can be earlier than where the pattern stopped.

An application that needs the found text itself gives `inspect` or `begin` a `FoundValueReceiver`. The audit
library has one that fingerprints each value, so a record can be searched by a number inside a note.

- **Text goes to the receiver and nowhere else.** It is handed over while its part is examined. Nothing returned
  or cached holds it.
- **Only a pattern's match is handed over.** A model's answer can take in words around the value, and a
  field-name match is the whole value, which the application already has.
- **The value, without the words before it.** A pattern that reads a lead-in, such as `MRN:`, names the group
  that holds the value `value`. The span covers the whole match and the receiver gets the group.
- **A table's cells are not handed over.** A long column is decided from a sample.

### Markings and labels

A markings stage reads what a document says about its own handling and states a label for the whole content.

```mermaid
flowchart TD
    A[A label's recognizer matches in a part] --> B{Score reaches the stage threshold?}
    B -- yes --> Q{A legend inside quotation marks?}
    Q -- no --> C[The place states the label]
    Q -- yes --> D
    B -- no --> D[The place is a mention]
    C --> E{On a second page, or found by a second recognizer?}
    E -- yes --> F[Score plus the pipeline's boost, at most 1]
    E -- no --> G[Score unchanged]
    F --> H[Label stated in the classification]
    G --> H
    D --> I[Reported in the label finding, label not stated]
```

- **A quoted legend is a mention.** Instructions that tell a reader which legend to use put it in quotation
  marks: `mark each page with the legend "Use or disclosure of data ..."`. A legend that begins inside quotation
  marks opened earlier on its line does not state the label. A banner is a whole line, so this applies to legends
  only.
- **Where a marking counts is decided by the recognizer.** The banner recognizers read the marking zones at a high
  score. A second recognizer reads the same banners outside those zones at a score of 0.2, which a stage with a
  usual threshold does not accept. The parent package lists the label templates.
- **Agreement raises the score and never states a label by itself.** A banner that repeats on every page, or a
  banner together with a designation block, is surer than one line on one page. The score rises by the
  pipeline's context boost. A mention stays a mention however often it repeats.
- **One `LabelFinding` for each label seen.** It has whether the label is stated, the score, how many places and
  pages state it, how many mentions there are, the places themselves up to
  `CLASSIFICATION_MAX_SPANS_PER_FINDING`, and the CUI categories and dissemination controls the markings name.
- **A stated label goes into `ClassifiedData.labels`** with the version's digest and the recognizer as its
  source. The policy's rules then decide the level.
- **Repetition is counted by page.** The application hands the header of each page over as its own part with its
  page number. Parts with no page number count as one page.

```kotlin
val inspection = classifier.inspect(
    listOf(
        ContentPart("header", "CUI//SP-CTI//NOFORN", ContentKind.DOCUMENT_HEADER, page = 1),
        ContentPart("header", "CUI//SP-CTI//NOFORN", ContentKind.DOCUMENT_HEADER, page = 2),
    ),
)
val cui = inspection.labelFindings.single()
// cui.isStated is true, cui.pages is 2, cui.categories is [SP-CTI], cui.controls is [NOFORN]
```

### Long text

Text of any length is examined. A part longer than `CLASSIFICATION_PIECE_LENGTH` is cut into pieces that overlap
by `CLASSIFICATION_PIECE_OVERLAP`, and every stage runs over each piece.

```mermaid
flowchart LR
    subgraph Part
        direction LR
        A[Piece 1] -. shares its last 2,000 characters with .-> B[Piece 2] -. shares .-> C[Piece 3]
    end
```

- **A cut falls after a line break, or failing that a space,** within the last stretch of a piece, so a line or a
  word is not cut in two. Text with neither is cut at the full length.
- **Something across a cut is whole in the next piece.** That holds as long as the overlap is longer than the
  longest match together with the words before it that count as context.
- **Nothing is found twice.** A match that ends inside the stretch a piece shares with the one before it was
  already found there and is dropped. Positions always count from the start of the part.
- **A pattern marked whole value** can only match a part that is one piece.
- **A model is sent each piece as its own unit.** The worker cuts a piece further to the length its model reads.

The cost of examining text grows in step with its length, so the application decides how much to hand over. A
whole document in one part is examined correctly. Handing it over page by page through an `Examination` keeps
memory small and gives every finding a page.

### Coverage

Every inspection says how much of the content was examined.

| Reason for a gap | Meaning |
| --- | --- |
| `PATTERN_STOPPED` | A pattern read too much or ran too long on the part. |
| `MODEL_UNAVAILABLE` | A model stage could not run at all. |
| `MODEL_FAILED` | A model stage ran and failed on the part. |
| `LEFT_OUT` | The application did not hand the content over. |

- **Findings are kept.** A gap in one part does not discard what was found there or anywhere else.
- **A gap makes the classification incomplete.** `ClassifiedData.isComplete` is false, so the data is handled at
  the strictest level, because data types may be missing.
- **Gaps are named by path and page,** up to `CLASSIFICATION_MAX_GAPS_REPORTED`. All are counted.
- **Stopping early.** A level can only rise as more content is examined. An application that needs only the level
  may stop once `Examination.classified` is at the strictest level and call `leaveOut` for the rest. An
  application that needs every place the data is has to hand over everything.

### Tables

`inspectTable` decides what each column of a table holds. The cells of a column are alike, so most columns do not
need every cell examined.

```mermaid
flowchart TD
    A[Column] --> B{More cells than the sample size?}
    B -- no --> W[Examine every cell]
    B -- yes --> C[Take a sample spread evenly over the rows]
    C --> D{Sampled cells average 40 characters or more?}
    D -- yes --> W
    D -- no --> S[Examine the sample only]
```

- **A cell is examined as a table cell under the path `table.column`.** The column's name counts as its field
  name, so a column named `ssn` is classified by name whatever its cells hold.
- **A column of free text is examined whole.** A comments column is where one sensitive value hides among
  thousands of harmless ones, and a sample would miss it.
- **A data type found in any examined cell is stated for the column.** Nothing here weighs how many cells hold
  it, because stating too much leads to stricter handling and stating too little does not.
- **A sampled column says so.** `ColumnInspection.isSampled` is true, and a finding's count is of the sample. A
  data type that appears in few cells of a sampled column can be missed. An application that cannot accept that
  hands the cells over as parts through `inspect`, which examines every one.
- **Sampling does not mark the classification incomplete.** The application chose it by calling `inspectTable`.

The sample size is `CLASSIFICATION_TABLE_SAMPLE_CELLS`, the length from which a column counts as free text is
`CLASSIFICATION_TABLE_FREE_TEXT_LENGTH`, and cells are examined `CLASSIFICATION_TABLE_BATCH_CELLS` at a time.

### Not examining the same content twice

A `PipelineClassifier` given a `FindingsCache` asks it for each part before running any stage. A part found there
takes its findings from the cache and no stage runs over it. Re-examining a document after a small edit then costs
only its changed blocks, and a page of boilerplate is examined once however many documents carry it.

```mermaid
flowchart TD
    A[Part] --> B{Entry under the part's key?}
    B -- no --> E[Run every stage]
    B -- yes --> C{Seal matches?}
    C -- no --> E
    C -- yes --> D[Use the kept findings]
    E --> F{Any gap?}
    F -- no --> G[Keep the findings]
    F -- yes --> H[Keep nothing, so the part is examined again next time]
```

- **The key covers everything the findings depend on:** the version's digest, the kind of content, the text, and
  for a kind with a field name the path. A document block's path is only its position, so it is left out and the
  same block on another page is found.
- **An entry holds positions, data type and label IDs, and marking words.** It never holds text.
- **The key is a keyed digest (HMAC-SHA256).** Without the secret, the store cannot be searched for a known value.
- **Each entry is sealed with the same secret.** An entry changed in the store fails its seal and reads as absent.
  Otherwise someone able to write to the store could make sensitive content classify as holding nothing.
- **A part with a gap is not kept.**

| Cache | Where | Secret | Use |
| --- | --- | --- | --- |
| `MemoryFindingsCache` | In memory, up to `CLASSIFICATION_FINDINGS_CACHE_ENTRIES` entries | Made when created | One process, nothing to set up |
| `StoredFindingsCache` | The `classification_cached_findings` table | Given by the application, 32 bytes or more | Shared by processes and kept across restarts |

`StoredFindingsCache.removeExaminedBefore` and `removeOfVersion` remove entries. Nothing removes them otherwise.
An application writes its own store by extending `FindingsCache`.

### Limits

A regular expression cannot be interrupted once it starts, and some take very long on some inputs.

- Every character an expression reads is counted. An expression is stopped when it reads more than 2,000 times the
  length of its piece, runs past `CLASSIFICATION_PATTERN_DEADLINE_MILLIS`, or uses up the budget of its piece,
  `CLASSIFICATION_REGEX_READ_BUDGET`.
- The part then has a gap, so the result has `isComplete` false and the data is handled at the strictest level.
- Neither a value nor an expression is ever logged.

## TODO

- [ ] Let a markings stage list the labels it looks for. Today it looks for every label made from a template.
- [ ] Portion marks of classified documents, such as `(S)` and `(TS//NF)`. Only the CUI portion mark is read.

- [ ] Recognizers an administrator defines, once there is a safe way to accept an expression.
