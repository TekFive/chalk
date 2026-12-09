# org.tekfive.chalk.scenarios

This package is test code and ships nothing. Its tests run whole scenarios against classification, anonymization,
and the audit ledger together. A scenario does what an application would do, from content coming in to an officer searching the
history, and checks what the library answers. It also measures how much of the sensitive data in labeled samples
the classification pipelines find.

Policy is the application's job, so no scenario tests who may do what. A scenario tests that the library
records, finds, keeps, and removes what it should.

## Terms

| Term | Meaning | Example |
| --- | --- | --- |
| Scenario | One test that runs a story from start to end through the library. | A marked document is brought in, sent, and found again |
| Labeled sample | Made-up content with the data it holds marked by a person. | A note with a name and a date marked |
| Labeled document | A made-up document of several pages with its parts, the data in them, and its handling labels. | A work statement with CUI banners |
| Labeled place | One marked stretch of a sample's text. | The nine digits of a Social Security number |
| Found | A labeled place the pipeline reported with the right data type. | |
| Missed | A labeled place the pipeline did not report. | |
| Wrong | A place the pipeline reported that no label covers. | An order number reported as a routing number |
| Recall | Of the labeled places, the share that were found. | 171 of 189 is 90% |
| Precision | Of the places reported, the share that were right. | 171 of 252 is 68% |
| Floor | The least recall or precision a scenario accepts before it fails. | Recall of at least 85% |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `Scenario`, `StageSpec` (Scenario.kt) | The base of every scenario: classification and the ledger wired together on an empty schema, and helpers for data types, labels, levels, counterparties, and pipelines. |
| `ScenarioDatabase`, `ScenarioSchema` (ScenarioDatabase.kt) | One PostgreSQL server in Docker for the test run, and one schema for each scenario. |
| `ScenarioClock` (ScenarioClock.kt) | A clock a scenario sets by hand. |
| `ScenarioModels` (ScenarioModels.kt) | One pool of model workers for the test run. |
| `NeedsModels` (NeedsModels.kt) | Marks a scenario that runs only where the models are installed. |
| `LabeledSample`, `ExpectedSpan` (accuracy/LabeledSample.kt) | One sample and its labeled places, and the format they are written in. |
| `LabeledDocument` (accuracy/LabeledDocument.kt) | One document: its parts and the handling labels it should be given. |
| `AccuracyMeasurement` (accuracy/AccuracyMeasurement.kt) | Runs samples or documents through a published pipeline and compares the result with the labels. |
| `AccuracyReport`, `TypeScore`, `Disagreement`, `LabelOutcome` (accuracy/AccuracyReport.kt) | The figures for each data type, every miss and wrong report, and the labels of each document. |
| `LeakMeasurement` (accuracy/LeakMeasurement.kt) | Anonymizes samples or documents and counts how much of the labeled data can still be read. |
| `LeakReport`, `LeakScore`, `Leak` (accuracy/LeakReport.kt) | The figures for each data type, and every place left readable. |

| Scenarios | What they run |
| --- | --- |
| `IntakeScenarios` | Values classified by a pipeline, brought in, viewed, sent, and found again by value. |
| `RetentionScenarios` | The data type found decides the level, and the level decides how long history is kept. |
| `DocumentScenarios` | A document's own marking decides its level and who may receive it. |
| `FoundValueScenarios` | A note and a paged document found by a number inside their text, and a corrected note. |
| `RecognizerScenarios` | Field names and numbers that are easy to misread, each with the exact data types expected. |
| `AnonymizationScenarios` | A record, a note, and a paged document with the data a pipeline finds in them hidden by a profile, by recognizers and by a model. |
| `AnonymizationLeakScenarios` | How much of the labeled samples and documents can still be read after every data type is redacted, by recognizers alone and by every stage. |
| `ClassificationAccuracyScenarios` | Recognizers, each model, and all stages together over the labeled samples. |
| `DocumentAccuracyScenarios` | A markings stage, recognizers, and models over the labeled documents. |
| `AccuracyMeasurementScenarios` | The accuracy and leak measurements themselves count correctly. |

## Architecture

### One server, one schema for each scenario

```mermaid
flowchart LR
    A[First scenario] --> B[Start PostgreSQL in Docker]
    B --> C[Create a schema]
    C --> D[Install every table]
    D --> E[Run the scenario]
    E --> F[Drop the schema]
    F --> G[Next scenario creates its own schema]
```

- The server starts once for the test run and is removed when the tests end. Starting it takes a few seconds.
  Each scenario after the first takes well under a second to set up.
- A scenario never sees what another stored.
- `SCENARIO_POSTGRES_IMAGE` names the image. The default is `postgres:17`.
- `SCENARIO_POSTGRES_START_ATTEMPTS` is how many times the container is tried. The default is 3. Docker can fail
  to publish a new container's port, and one failed start would otherwise fail a scenario.
- Docker must be running. The tests outside this package still use `CHALK_TEST_JDBC_URL` and are skipped
  without it.

### What a scenario gets

`Scenario` wires the library the way an application does: an audit stage in the database, the change, data,
and event chains, the relay with its search index, search, reference reading, both pruners, and both verifiers.
Each has its own key. Data is handled at one level, `Restricted`, kept for 30 days, until the scenario adds a
level.

| Helper | Use |
| --- | --- |
| `pipeline(name, stages...)` | Defines and publishes a pipeline and returns its classifier. Stages are `recognizers(...)`, `model(...)`, and `markings()`. |
| `dataType(template)`, `label(template)` | The data type or label of a template, created on first use. |
| `level(name, retentionDays, dataTypes, labels)` | Adds a stricter level and the rules that put data at it. |
| `counterparty(name, level)` | A system outside the application, rated to receive data up to a level. |
| `relay()` | Moves held entries into their chains and indexes them. Search reads the chains, so call it before searching. |
| `clock.now = day(n)` | Moves time, for retention and expiry. |

A scenario calls the library directly for everything else, so it reads like the application code it stands for.

```kotlin
class IntakeScenarios : Scenario() {
    @Test
    fun `a value a pipeline found is the value the record is later found by`() {
        val intake = pipeline("Intake", recognizers(DataTypeTemplate.US_SSN))
        val values = mapOf("patient.ssn" to "536-90-4399")

        val record = audit.bringIn(clerk, importType.ref("import-1"), intake.classify(values), values)
        relay()
        val found = search.byValue(investigator, dataType(DataTypeTemplate.US_SSN), "536 90 4399")

        assertEquals(setOf(record.id), found.recordIds)
    }
}
```

### Labeled samples

A sample file is `src/test/resources/accuracy/<name>.txt`, one sample to a line.

```text
TEXT note :: Seen by Dr. [[PERSON|Priya Raman]] on [[DATE_TIME|01/12/2027]].
FIELD bank.account_number :: [[US_BANK_NUMBER/ACCOUNT_NUMBER|004417720936]]
TEXT note :: She is a [[AGE|67-year-old]] [[?GENDER_IDENTITY|woman]].
TEXT log :: Processed batch 123456780 with 0 errors.
```

| Written | Meaning |
| --- | --- |
| `KIND path :: text` | The kind of content, its path, and its text. The last part of a field's path is the field's name. |
| `[[TEMPLATE\|value]]` | The value is of this data type and must be found. |
| `[[TEMPLATE/OTHER\|value]]` | Either data type is a right answer. |
| `[[?TEMPLATE\|value]]` | Reporting the value is neither required nor wrong. |
| Text with no mark | Anything reported in it is wrong. `lookalikes.txt` is made of these. |

A document file is `src/test/resources/accuracy/documents/<name>.txt`. Each line is one part of the document with
its page, and one line names the handling labels the document's own markings state.

```text
LABELS :: CUI
DOCUMENT_HEADER p1.header@1 :: CUI
DOCUMENT_BODY p2.cor@2 :: The representative is [[PERSON|James T. Whitaker]], [[PHONE_NUMBER|(703) 555-0148]].
DOCUMENT_FOOTER p2.footer@2 :: CUI
```

The documents are the kinds a proposal team handles: a resume in a proposal volume, a work statement marked CUI,
solicitation instructions that only quote markings, a payment enrollment form, an export-controlled report, a
memorandum laid out as a classified one, and a performance assessment with a marking from before CUI.

Every value in every sample is made up. Numbers that carry a check digit have a valid one, because a recognizer
checks it.

### How a measurement counts

- A labeled place is found when the pipeline reports its data type anywhere inside it. A match a little shorter
  or longer than the label still counts.
- A reported place that touches no label of its data type is wrong, whatever else is there.
- Only the data types a pipeline can find are scored. A name in a sentence does not count against a pipeline of
  recognizers, which read no sentences.
- Samples are examined in batches. A document is examined by itself, because a marking that repeats from page to
  page is read differently from one that appears once.
- A measurement stops when part of a sample could not be examined, because a gap would hide misses.

Each accuracy scenario writes its report to `build/reports/accuracy/<name>.md`: a row for each data type, then
every miss and every wrong report with the sample's file and line.

### Floors

An accuracy scenario fails when recall or precision falls under its floor. A floor is a few points under the
figure measured when it was set, so a model that answers slightly differently on another machine still passes.
Raise a floor when its figure improves. The figures come from a few hundred made-up places, so they show where a
pipeline is weak and whether it got worse. They are not a claim about real records.

### What is left after anonymization

`LeakMeasurement` anonymizes the same samples and documents with every data type redacted, and counts for each
labeled place how many of its letters and digits are still there.

| Outcome | Meaning |
| --- | --- |
| Hidden | None of the place is left. |
| Partly left | Some of it is left, such as `to penicillin` of `Allergic to penicillin`. |
| Untouched | All of it is left. |

- The leak rate is the share of labeled places that are partly left or untouched. It is higher than one minus
  recall, because the accuracy measurement counts a place as found when any of it was reported.
- The report also gives the share of unlabeled text that was replaced. A leak scenario limits it, because an
  anonymizer that replaced everything would leak nothing.
- A leak scenario fails when a figure rises over its ceiling, which sits a few points over the measured figure.
- The new text is rebuilt from the positions the anonymizer reports and compared with the text it returned, so a
  replacement that was reported and not made cannot count as hiding anything.

### Running the models

The model scenarios run when `CLASSIFICATION_MODEL_PYTHON_EXECUTABLE` names an interpreter that has the worker's
packages and models. Without it they are skipped and the rest run.

```bash
CLASSIFICATION_MODEL_PYTHON_EXECUTABLE=/path/to/.venv/bin/python ./gradlew test --tests 'org.tekfive.chalk.scenarios.*'
```

- **No graphics card is needed.** The three models run on a processor. Install the processor build of torch
  first, which is a fraction of the size of the default one:

```bash
python3 -m venv /path/to/.venv
/path/to/.venv/bin/pip install torch --index-url https://download.pytorch.org/whl/cpu
/path/to/.venv/bin/pip install -r src/main/python/requirements.txt
HF_HOME=/path/to/models /path/to/.venv/bin/python src/main/python/model_worker/download_models.py
```

- Set `HF_HOME` to the same directory when running the tests. The worker never downloads, so it reads the models
  from there.
- The environment and the models take about 3.6 GB of disk.
- On four processor cores the model scenarios add about two and a half minutes to a run.

## TODO

- Fix what the measurements still show. The reports list each case. The larger ones: the medical model reports
  words about procedures and keys as diagnostic procedures, and GLiNER misses most values that stand alone in a
  field.
- The recognizers do not find a date written in words ("last month", "Friday") or a year alone. A model stage
  does. They also do not find a procedure code with no word that says what it is, such as "Office visit 99213".
- The checksums of a provider identifier, a card number, and an NHS number are passed by one number in ten, as
  the routing-number checksum is. No sample shows a wrong report from them yet. Add lookalikes that would.
- Measure on more samples, and on samples a second person labeled.
- Search by value reaches a value inside text only when a pattern found it. Values a model found, and values
  inside the cells of a table, are not searchable.
- Move the database tests outside this package to this harness, or leave them, once the harness has been used.
