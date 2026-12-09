CHALK is a Kotlin library TekFive applications use to classify sensitive data, to hide it in content that is sent
on, and to keep a tamper-evident audit history of what happens to it. It is a single Gradle module, published for other projects to depend on.

# Repository layout

```text
.
├── build.gradle.kts            # The one module: dependencies, the version, and publishing.
├── settings.gradle.kts
├── .github/workflows/          # Release and publish workflows.
└── src/
    ├── main/kotlin/            # The library, under the package org.tekfive.chalk.
    ├── main/python/            # The classification model worker. Its README.md says how to install it.
    ├── test/kotlin/            # Kotlin tests. The `scenarios` package holds the scenario harness.
    ├── test/python/            # Tests of the model worker.
    └── test/resources/         # Labeled samples for the accuracy scenarios, and a stand-in for spaCy.
```

Each source package has a `_package.md` that explains it. Start with
`src/main/kotlin/org/tekfive/chalk/_package.md`, and read a package's own file before changing its code.

## Priorities

1. **Security.** Applications use this library to protect regulated data such as health records. A change must
   not weaken what the ledger proves or what the classification finds.
2. **Simplicity.** Prefer the simple solution and simple code.

## Non-negotiable rules

* ALWAYS create `_package.md` or check if it needs to be updated when you change code. Use the `package-meta` skill
  for this.
* NEVER add third party dependencies, Gradle plugins, or GitHub Actions without first getting user confirmation.
* NEVER create a branch or worktree in the project without first getting user confirmation.
* NEVER add the agent identity to a git commit.
* NEVER change anything I didn't ask you to without first confirming.
* NEVER put real personal data, health data, credentials, or customer data in code, tests, examples, or logs.
  Tests use invented values only.
* NEVER log or include in an exception message the content being classified, anonymized, or audited.

## Package rules

* `org.tekfive.chalk.classification`, `org.tekfive.chalk.anonymization`, and `org.tekfive.chalk.resource` must
  never import from `org.tekfive.chalk.audit`. An application may classify and anonymize without the ledger.
  `audit` may use them: it supplies the recorder that puts the ledger behind an anonymizer.
* `org.tekfive.chalk.classification` must never import from `org.tekfive.chalk.anonymization`.
* The library never reads a key or a secret setting. The application passes each key to a constructor.
* Declare every setting with `Ack` in the class that uses it most.

## Commands

Run from the repository root with the Gradle wrapper. Never install Gradle.

| Command | Use |
| --- | --- |
| `./gradlew compileKotlin compileTestKotlin` | The fast check while working. |
| `./gradlew test` | The Kotlin tests. Docker must be running. See [Tests](#tests) for what is skipped. |
| `./gradlew test --tests 'org.tekfive.chalk.scenarios.*'` | Only the scenarios. |
| `python3 -B -m unittest discover --start-directory src/test/python` | The model worker's tests. They need `python3` 3.10 or newer and nothing installed. |
| `./gradlew build` | Compile, test, and build the jars. |

## Tests

The Kotlin tests get a database in two ways.

* **Scenarios** in `src/test/kotlin/org/tekfive/chalk/scenarios` wire classification and the ledger together the
  way an application would and run whole stories. They start their own PostgreSQL 17 in Docker with Testcontainers,
  so they need Docker and no settings. Read that package's `_package.md` before adding a scenario. Prefer a
  scenario for a new test of behavior an application would see.
* **The other PostgreSQL tests** run only when `CHALK_TEST_JDBC_URL`, `CHALK_TEST_JDBC_USER`, and
  `CHALK_TEST_JDBC_PASSWORD` name a throwaway PostgreSQL 17 database whose login may create schemas and the
  `citext` extension. Without them these tests are skipped, and a run still reports success.

Every test works in a schema of its own and drops it. A change to code that touches the database is not verified
until both kinds have run. Scenarios that ask a language model are skipped unless
`CLASSIFICATION_MODEL_PYTHON_EXECUTABLE` names an interpreter with the worker's packages and models.

## Releases

The version is `version` in `build.gradle.kts`. The workflows in `.github/workflows/` release it; `README.md`
describes them. Do not raise the version, tag, or run a release unless the user asks.

## Work directions

* When the session starts, ask the user what the max number of sub-agents to use concurrently should be. If the
  user allows additional sub-agents, use them as needed to improve the result and speed of the session's tasks.
* If my request is ambiguous, ask one clarifying question before doing anything.
* The code is the source of truth. When the code and the documentation disagree, point that out and follow the
  code.
* Ask before adding tests, and never weaken a test to make it pass.
* Do not commit code without direction from the user.
