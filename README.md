# CHALK

CHALK stands for **C**lassification and **H**ash-chained **A**udit **L**edger for **K**otlin.

A Kotlin library for applications that handle sensitive data. It does three things:

- **Classification.** An organization describes its sensitive data in its own terms: the kinds of data it
  handles, the labels that can be put on an item, and the levels of care data needs. Pipelines then examine
  content and report which kinds of data it holds, using patterns, word lists, field-name rules, and optional
  language models.
- **Anonymization.** Content that has to go somewhere the original may not, such as a language model or a test
  system, has the sensitive data a pipeline finds in it replaced. The application chooses a method for each kind
  of data: remove, redact, mask, a pseudonym, a made-up value, a moved date, or a year. It works on records and
  tables, where a value is hidden whole, and on text and documents, where it is replaced inside a sentence.
  Replacements that stand for one value can be put back later from a mapping the application holds.
- **Audit ledger.** A history of who did what to which data, and when. Entries are linked by hashes, so editing
  or removing one breaks the link to the entries after it, and a check finds where. The history of where data
  went stores which records and fields were involved and keyed fingerprints of the values people search by,
  never the data. Content an entry does carry, such as a copy of a changed row, is stored encrypted.

The ledger reads the classification policy to decide how carefully to record what happens to a piece of data.
Classification and anonymization can also be used by themselves, without the ledger.

## Documentation

Each source package has a `_package.md` that explains its terms, its types, its database tables, and its design.

| Package | Covers |
| --- | --- |
| [`org.tekfive.chalk`](src/main/kotlin/org/tekfive/chalk/_package.md) | How the packages fit together |
| [`classification`](src/main/kotlin/org/tekfive/chalk/classification/_package.md) | Data types, labels, sensitivity levels, rules, counterparty ratings, and templates |
| [`classification.recognizer`](src/main/kotlin/org/tekfive/chalk/classification/recognizer/_package.md) | How a data type is found: expressions, word lists, and the checks that confirm a match |
| [`classification.pipeline`](src/main/kotlin/org/tekfive/chalk/classification/pipeline/_package.md) | Examining records, documents, and tables in stages, and publishing a pipeline |
| [`classification.model`](src/main/kotlin/org/tekfive/chalk/classification/model/_package.md) | Language models that run in Python worker processes |
| [`anonymization`](src/main/kotlin/org/tekfive/chalk/anonymization/_package.md) | Hiding what a pipeline finds: methods, profiles, tables, pseudonyms, synthetic values, and restoring |
| [`resource`](src/main/kotlin/org/tekfive/chalk/resource/_package.md) | Naming the things a record can be about, and tables whose changes name who made them |
| [`audit`](src/main/kotlin/org/tekfive/chalk/audit/_package.md) | Chains, stages, the relay, verification, checkpoints, retention, and the keys an application supplies |
| [`audit.change`](src/main/kotlin/org/tekfive/chalk/audit/change/_package.md) | Who changed a row, with its values before and after |
| [`audit.data`](src/main/kotlin/org/tekfive/chalk/audit/data/_package.md) | Where sensitive data came from, who saw it, and where it went |
| [`audit.event`](src/main/kotlin/org/tekfive/chalk/audit/event/_package.md) | Events an application declares, such as sign-ins |
| [`audit.search`](src/main/kotlin/org/tekfive/chalk/audit/search/_package.md) | Answering an investigator's questions from the chains |

The model worker has its own guide: [`src/main/python/README.md`](src/main/python/README.md).

## Requirements

- Java 21+
- Kotlin 2.x
- PostgreSQL, with the `citext` extension available
- Python 3.10+ only if a pipeline uses a language model
- Docker to run the tests

## Installation

Add JitPack to your dependency repositories:

```kotlin
repositories {
    mavenCentral()
    maven("https://jitpack.io")
}
```

Then add CHALK:

```kotlin
implementation("com.github.TekFive:chalk:v0.1.0")
```

CHALK is built on [KEEP](https://github.com/TekFive/keep) and brings it, with Exposed, HikariCP, Tink, ACK, and
JFK, as a dependency.

## What the application supplies

- **A database.** CHALK works through a KEEP `DatabaseHandle`. Each part creates its own tables: call `install`
  on `ClassificationSchema`, `PipelineSchema`, `ChangeAuditSchema`, `DataAuditSchema`, and `EventAuditSchema`
  for the parts you use.
- **Keys.** CHALK never looks for a key and reads no secret setting. The application loads each Tink key the way
  it protects its keys and passes it to a constructor. The [`audit`](src/main/kotlin/org/tekfive/chalk/audit/_package.md)
  guide lists the keys and what losing each one costs.
- **Access decisions.** The ledger records every search and report before it returns anything. Deciding who may
  search is the application's job.
- **The model worker's files**, if a pipeline uses a language model. The published jar does not carry the Python
  files. Copy `src/main/python` and set `CLASSIFICATION_MODEL_PYTHON_ROOT` and
  `CLASSIFICATION_MODEL_PYTHON_EXECUTABLE`.

Limits and intervals are settings read with ACK, most of them named `AUDIT_*`, `DATA_*`, `CLASSIFICATION_*`, or
`ANONYMIZATION_*`.
Each is declared, with its default and description, in the class that uses it.

## Development

```bash
./gradlew build
python3 -B -m unittest discover --start-directory src/test/python
```

Docker must be running. The scenario tests in `src/test/kotlin/org/tekfive/chalk/scenarios` wire classification
and the ledger together the way an application would, and start their own PostgreSQL 17 container with
Testcontainers. Their [guide](src/test/kotlin/org/tekfive/chalk/scenarios/_package.md) describes the harness, the
labeled samples, and the accuracy reports written to `build/reports/accuracy`.

The other tests that need PostgreSQL are skipped unless a test database is named:

```bash
export CHALK_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/postgres
export CHALK_TEST_JDBC_USER=postgres
export CHALK_TEST_JDBC_PASSWORD=<password>
./gradlew test
```

Use a throwaway PostgreSQL 17 database. Each test creates a schema of its own, with the `citext` extension in it,
and drops it afterward. The model worker's tests replace the model libraries, so they need `python3` and nothing
installed.

Scenarios that ask a language model are skipped unless `CLASSIFICATION_MODEL_PYTHON_EXECUTABLE` names a Python
interpreter with the worker's packages and models. [`src/main/python/README.md`](src/main/python/README.md) says
how to install them.

## Releases

The release version is `version` in `build.gradle.kts`, written without a `v`.

| Workflow | What it does |
| --- | --- |
| `release-and-publish` | Runs `release`, then `publish`. This is the one to run for a normal release. |
| `release` | Runs the tests, except the scenarios that need language models, creates the tag and GitHub release `v<version>`, and waits for JitPack to build it. Running it again for the same version replaces that release and tag. |
| `publish` | Publishes the jar and its sources to this repository's GitHub Packages registry. A published version cannot be replaced, so raise the version first. |

To release: raise `version`, commit and push, then run `release-and-publish` from the Actions tab.
