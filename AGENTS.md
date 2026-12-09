CHALK is a Kotlin library TekFive applications use to classify sensitive data and to keep a tamper-evident audit
history of what happens to it. It is a single Gradle module, published for other projects to depend on.

# Repository layout

```text
.
├── build.gradle.kts            # The one module: dependencies, the version, and publishing.
├── settings.gradle.kts
├── .github/workflows/          # Release and publish workflows.
└── src/
    ├── main/kotlin/            # The library, under the package org.tekfive.chalk.
    ├── main/python/            # The classification model worker. Its README.md says how to install it.
    ├── test/kotlin/            # Kotlin tests.
    ├── test/python/            # Tests of the model worker.
    └── test/resources/         # A stand-in for spaCy that the Kotlin tests give the worker.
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
* NEVER log or include in an exception message the content being classified or audited.

## Package rules

* `org.tekfive.chalk.classification` and `org.tekfive.chalk.resource` must never import from
  `org.tekfive.chalk.audit`. An application may use classification without the ledger.
* The library never reads a key or a secret setting. The application passes each key to a constructor.
* Declare every setting with `Ack` in the class that uses it most.

## Commands

Run from the repository root with the Gradle wrapper. Never install Gradle.

| Command | Use |
| --- | --- |
| `./gradlew compileKotlin compileTestKotlin` | The fast check while working. |
| `./gradlew test` | The Kotlin tests. The PostgreSQL tests are skipped unless `CHALK_TEST_JDBC_URL` is set. |
| `python3 -B -m unittest discover --start-directory src/test/python` | The model worker's tests. They need `python3` 3.10 or newer and nothing installed. |
| `./gradlew build` | Compile, test, and build the jars. |

To run the PostgreSQL tests, set `CHALK_TEST_JDBC_URL`, `CHALK_TEST_JDBC_USER`, and `CHALK_TEST_JDBC_PASSWORD` to a
throwaway PostgreSQL 17 database whose login may create schemas and the `citext` extension. Each test works in a
schema of its own and drops it. A change to code that touches the database is not verified until these tests have
run.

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
