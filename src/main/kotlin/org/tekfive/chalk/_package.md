# org.tekfive.chalk

This library does three jobs for an application that handles sensitive data. It lets the organization describe
which of its data is sensitive and finds that data in content. It hides that data in content that has to go
somewhere the original may not. It also keeps a history of what happened to the data that cannot be quietly changed
afterward.

The two jobs meet in one place: the audit history asks the classification policy how carefully to record what
happens to a piece of data.

## Subpackages

| Package | Responsibility |
| --- | --- |
| [`anonymization`](anonymization/_package.md) | Hiding the sensitive data a pipeline finds in content, by a method the application chooses for each data type. |
| [`audit`](audit/_package.md) | The audit ledger: hash-linked chains of entries, the stage and relay that fill them, verification, checkpoints, and pruning. |
| [`classification`](classification/_package.md) | Data types, labels, sensitivity levels, and the filters that choose a level, plus the pipelines that find sensitive data in content. |
| [`resource`](resource/_package.md) | Names for the things a record can be about, and a table whose every change must say who made it. |

## Architecture

### Which package may use which

```mermaid
flowchart LR
    audit --> classification
    audit --> anonymization
    audit --> resource
    anonymization --> classification
    classification --> resource
```

- `classification`, `anonymization`, and `resource` never use `audit`. An application can classify and anonymize
  data without keeping a ledger, and record policy changes its own way.
- `audit` uses all three. It reads the sensitivity policy to decide what to record, and it writes the changes of
  audited tables, the classification policy tables among them, to the change chain. It also supplies the recorder
  that writes each anonymization and restore to the event chain.
