# org.tekfive.chalk.classification.model

This package finds data that no pattern can describe, such as a person's name in a sentence, by asking a language
model. The models run in Python worker processes that this package starts, feeds, and stops. The `pipeline` package
decides when a model is asked and what its answers mean.

## Terms

| Term | Meaning | Example |
| --- | --- | --- |
| Model | A trained program that marks spans of text with labels. | GLiNER |
| Label | The name a model gives to what it found. | `person`, `DISEASE_DISORDER` |
| Shape | What the text of an answer must look like for its label to be believed. | A person's name has no digits |
| Prompted model | A model that looks for whatever labels it is given. | GLiNER |
| Fixed model | A model that always reports its own set of labels. | spaCy, Medical NER |
| Unit | One value sent to a model, with a number the answer refers to. | Unit 3 is the note's text |
| Worker | A Python process that keeps models loaded and answers requests. | |
| Manifest | The file that lists the models a worker may load. | `models.json` |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `ClassificationModel`, `ModelLabel` (ClassificationModel.kt) | The models a stage can ask, and the data type template each of a model's labels means. |
| `AnswerShape` (AnswerShape.kt) | Rules out an answer whose text cannot be what its label says. |
| `ModelProvider`, `ModelRequest`, `ModelUnit`, `ModelMatch`, `ModelAnalysis`, `ModelUnavailable` (ModelProvider.kt) | What it means to run a model, apart from how it is run. |
| `PythonModelWorkers`, `ModelWorkerLimits`, `RestartBudget` (PythonModelWorkers.kt) | The pool of worker processes. Implements `ModelProvider`. |
| `WorkerSlot`, `WorkerProcess` (WorkerProcess.kt) | One place in the pool and one running process. |
| `WorkerLauncher`, `WorkerLaunch`, `DirectWorkerLauncher` (WorkerLauncher.kt) | Starts a worker process. An application supplies its own to run the worker under its own controls. |
| `ModelWorkerProtocol` (ModelWorkerProtocol.kt) | The messages exchanged with a worker, and the checks on every answer. |
| `CodePointOffsets` (CodePointOffsets.kt) | Converts the positions Python reports into the JVM's. |
| `ModelWorkerFiles` (ModelWorkerFiles.kt) | Finds the worker's script and manifest, and identifies the manifest. |

The worker itself is Python, in `src/main/python/model_worker`. Its `README.md` one directory up says how to
install it.

This package has no tables.

## Architecture

### Three models

| Model | Kind | Finds |
| --- | --- | --- |
| spaCy | Fixed | People, places, dates and times, nationalities and groups |
| Medical NER | Fixed | Diseases, medications, procedures, symptoms, lab values, dosages, history |
| GLiNER | Prompted | People, addresses and places, dates, phone numbers, account and identity numbers, and more |

`ClassificationModel` lists each model's labels and the template each label means. A label that is not listed is
ignored, so a model can report more than the system acts on. A model is added in two places together: an entry
here and an entry in the worker's manifest with the same key.

### An answer must look like what it claims

A model labels whatever it is shown, and its score does not tell a right answer from a wrong one. GLiNER gives
"She" at the start of a sentence a score of 0.98 as a person, the same as a real name. spaCy calls a bare account
number a date. A threshold cannot separate these, so each label has a shape its answer's text must have.

| Shape | The text must | Ruled out |
| --- | --- | --- |
| Name | Be capitalized words with no digits, and not only pronouns and roles | `She`, `Patient`, `applicant`, a token |
| Place | Have a capitalized word, and not be one code | `front desk`, `room 415`, `M54.5` |
| Date | Be a date or time in words or a usual numeric form | `449871265`, `67-year-old`, `AWS_ACCESS_KEY_ID` |
| Words | Have none of the characters of a setting's name | `api_key` |
| Any | Nothing | |

- People, nationalities and groups take the name shape, places the place shape, dates and times the date shape,
  and every label of the medical model the words shape. Every other label takes any text.
- A shape is frozen into a published pipeline version with its label.
- **A name written in lowercase is not believed.** That is the price of not reporting "patient" and "nobody".
- **A value alone in a field is the recognizers' job.** GLiNER finds an SSN after the letters "SSN" in a
  sentence and misses the same digits alone in a field, whatever name is put before them. Run a recognizer stage
  beside a model stage.
- **The medical model answers for any text.** It reads "RSA PRIVATE KEY" as a diagnostic procedure. An application
  should give it clinical content only.

### What is where

```mermaid
flowchart LR
    A[PipelineClassifier] --> B[PythonModelWorkers]
    B -- request line --> C[model_worker.py]
    C -- answer line --> B
    C --> D[spaCy, Transformers, GLiNER]
    E[models.json] --> C
    E -. digest .-> B
```

| Decided in Kotlin | Decided in the worker's manifest |
| --- | --- |
| Which stage asks which model, the labels it acts on, thresholds | Which library runs a model, where its weights come from and at which exact revision, how long text is cut up |

### One request

A request and its answer are one line of JSON each.

- The request names a model by key and carries the lowest score to report, the labels for a prompted model, and
  the units.
- The answer carries, for each thing found, the unit, the start and end, the label, and a score from 0 to 1. It
  lists separately each unit the model failed on, with the class name of the error.
- More units than `CLASSIFICATION_MODEL_MAX_UNITS_PER_REQUEST`, or more bytes than
  `CLASSIFICATION_MODEL_MAX_REQUEST_BYTES`, are sent as several requests. A single unit too large to send is
  reported as failed.
- Python counts positions in code points and the JVM in UTF-16 units. `CodePointOffsets` converts every position.

### Nothing in an answer is trusted

`ModelWorkerProtocol` checks every field before it is used.

| Answer | Treated as | Effect |
| --- | --- | --- |
| Not JSON, wrong request id, a unit that was not sent, a position outside the text, a score outside 0 to 1 | Violation | The process is killed and replaced. |
| A well-formed refusal | Rejected | The request fails. The process stays. |
| No answer by the deadline, a line over the size limit, the process exiting | Failure | The process is killed and replaced. |

Every one of these reaches the caller as `ModelUnavailable`. The pipeline then marks the classification incomplete,
so the data is handled at the strictest level.

### The pool

- `CLASSIFICATION_MODEL_WORKER_COUNT` processes, each serving one request at a time. A caller borrows a free one or
  waits up to `CLASSIFICATION_MODEL_WORKER_WAIT_SECONDS`.
- A process starts when it is first needed and loads a model the first time that model is asked for. Both stay
  until the process ends.
- A failed process is replaced on the next request. Once more than `CLASSIFICATION_MODEL_RESTART_BUDGET` have
  failed within `CLASSIFICATION_MODEL_RESTART_WINDOW_SECONDS`, no process is started until the window has passed.
- `close` asks each process to stop and kills one that does not.

### Who starts the process

The pool decides what a worker is started with: the command, the working directory, and the whole environment. A
`WorkerLauncher` starts it.

- **The default** runs the worker as a plain child of the application.
- **An application's own launcher** runs it under the application's controls. An application that runs every
  native tool in a sandbox with no network and a read-only file system does the same for the worker, by wrapping
  the command.
- **A launcher may restrict the process further and must not give it more.** It passes the worker's standard
  input and output through unchanged, and it ends the worker when the process it returned is destroyed.

```kotlin
class SandboxLauncher : WorkerLauncher() {
    override fun start(launch: WorkerLaunch): Process {
        val wrapped = listOf("sandbox", "--no-network", "--") + launch.command
        return DirectWorkerLauncher.start(WorkerLaunch(wrapped, launch.workingDirectory, launch.environment))
    }
}

val models = PythonModelWorkers(SandboxLauncher())
```

### Protecting the data

The text a worker examines is the most sensitive thing the system holds.

- **Nothing a worker says is logged.** Request and answer lines are never logged. A worker's error output is read
  and thrown away. A worker's error reaches a log only as a class name that is shaped like one.
- **Failure messages are fixed text.** `ModelUnavailable` never carries a value.
- **A worker gets a small environment.** The application's environment can hold database passwords and keys. A worker
  runs large third-party libraries, so it is started with only the variables Python and those libraries read.
- **A worker never downloads.** It is started with downloads turned off. Models are installed ahead of time, each
  Hub model at the exact revision the manifest names.
- **One manifest per pool.** The pool records the manifest's SHA-256 when it is created. A worker reports the
  digest of the manifest it loaded, and a worker that loaded another one is not used. A published pipeline
  version records the same digest, so a version never runs against models other than those it was published with.

## TODO

- [ ] Check the bytes of installed model weights against a recorded hash. The manifest pins a revision, which the
      Hub resolves, but nothing here verifies what is on disk.
- [ ] The accuracy scenarios in the tests' `scenarios` package measure each model, and the reports under
      `build/reports/accuracy` list each miss and wrong report. What is left: the medical model
      reports words about procedures and keys as diagnostic procedures, GLiNER reports lab values as blood types
      and counts as medications, and it misses most values that stand alone in a field.
- [ ] Start the pool from the application and close it on shutdown, once the application starts the database.
- [ ] Ship the worker's Python files inside the published jar. An application that uses the library from a
      repository copies them from this source tree today and sets `CLASSIFICATION_MODEL_PYTHON_ROOT`.
