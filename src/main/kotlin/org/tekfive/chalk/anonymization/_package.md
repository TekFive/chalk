# org.tekfive.chalk.anonymization

This package hides sensitive data in content before the content goes somewhere the original may not, such as a
language model, a test system, or a person outside the organization. The application says which kinds of data to
hide and how. The package finds them with a classification pipeline and returns the content with each one replaced.

It works on both shapes of content a pipeline reads. In structured content, the fields of a record and the columns
of a table, a value is hidden whole and stays a valid value of its type. In unstructured content, a note or the text
of a document, a value is replaced inside a sentence and the words around it stay.

## Terms

| Term | Meaning | Example |
| --- | --- | --- |
| Method | One way of hiding a value. | Redact, mask |
| Treatment | The methods for one data type: one for a whole value and one for a value inside text. | Remove an `ssn` field, redact an SSN in a note |
| Profile | The treatments an application chose, by data type and by category, and what to do with everything else. | Redact direct identities, keep the rest |
| Whole value | A value that is one data type and nothing else. | A field named `ssn` holding `536-90-4399` |
| Stretch | The part of a longer text that one replacement covers. | The nine digits in "SSN 536-90-4399 on file" |
| Gap | A part a pipeline stage could not fully examine. | A model failed on a page |
| Replacement | The record of one stretch or whole value that was replaced: positions and no text. | Characters 4 to 15 became characters 4 to 32 |
| Value type | What a value must still be afterward, as the application's schema says. | A `visits` column holds numbers |
| Table plan | One decision per column of a table, made once and applied to every row. | Replace every `ssn` cell, examine every `notes` cell |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `Anonymizer`, `IncompleteExamination` (Anonymizer.kt) | Examines content with a pipeline and applies a profile to every part. Fails or redacts a part that has a gap. |
| `AnonymizationMethod`, `MethodContext` (AnonymizationMethod.kt) | The fixed list of methods and what each does to a value. |
| `AnonymizationProfile`, `Treatment`, `GapAction` (AnonymizationProfile.kt) | Which method each data type gets, and what happens to a part with a gap. |
| `ValueType` (ValueType.kt) | The types a value can be required to stay. |
| `Anonymized`, `AnonymizedPart`, `Replacement`, `AnonymizedTable` (Anonymized.kt) | The rewritten parts or table and where each replacement was made. |
| `TablePlan`, `ColumnPlan`, `ColumnAction` (TablePlan.kt) | The decision for each column of a table. |
| `PartRewriter`, `Found`, `Stretch` (PartRewriter.kt) | Decides what to replace in one part from the pipeline's findings, and replaces it. |
| `TableAnonymizer` (TableAnonymizer.kt) | Makes a table plan and applies it to rows. |

## Architecture

### Methods

| Method | What it leaves | Example |
| --- | --- | --- |
| `Remove` | Nothing. The field is absent from the result. Whole values only. | `ssn` is no longer a field |
| `Redact` | A placeholder that names the data type, or one the application chose. | `[US Social Security Number]` |
| `Mask` | The last few letters and digits, with the rest shown as `*`. | `****-****-****-1234` |
| `Keep` | The value as it is. | |

The table is in order of strictness, strictest first. Strictness decides between methods that apply to the same
text.

### How a profile chooses a treatment

```mermaid
flowchart TD
    A[A data type was found] --> B{Does the profile name it?}
    B -- yes --> C[That treatment]
    B -- no --> D{Does the profile name its category?}
    D -- yes --> E[The category's treatment]
    D -- no --> F[The treatment for everything else]
```

- The application must say what happens to everything else. There is no default, so a data type the profile
  does not mention is hidden or kept by a choice and not by oversight.
- A treatment names two methods because the two cases differ. A birthdate column can be removed, while a date in a
  sentence has to be replaced by something or the sentence breaks.

### How one part is rewritten

```mermaid
flowchart TD
    A[Findings of one part] --> B{Is any data type the whole value?}
    B -- yes --> C{Is its method Keep?}
    C -- no --> D[Replace the whole value]
    C -- yes --> E[Replace each stretch found inside]
    B -- no --> E
```

- **Whole value.** A data type is the whole value when the field's name says so, when the application declares it
  for the path, or when its match leaves only blank space around it.
- **Several data types for one whole value.** The strictest method among them is applied. If something found
  inside the value calls for a stricter method still, that method is applied to the whole value. A mask leaves
  characters readable, and those could belong to the stricter finding.
- **Stretches.** Findings that overlap are joined into one stretch and replaced together, by the strictest of
  their methods. A stretch is replaced once, so no piece of an overlapping finding is left beside the replacement.
- **A pattern's match** is replaced where the value itself is. Words the pattern read before it, such as `MRN:`,
  stay.
- **A model's match** can stop inside a word or include the space around the value. It is trimmed of blank space
  and then widened to the ends of the words it touches.

### Values that must keep their type

A value is handed over as text whatever it is. The application says, by path or by column name, which values must
stay a number, a date, a date with a time, or a boolean.

- Such a value is never a sentence, so anything found in it counts as the whole value.
- `Keep` and `Remove` leave a valid value of any type. `Redact` and `Mask` leave text.
- In a record, a method that would not leave a valid value gives way to removing the value. A number that cannot
  become a placeholder is not left readable.
- In a table plan the same case is an error, raised when the plan is made and not at some later row.

### Tables

```mermaid
flowchart TD
    A[One column] --> B{Did the application name it as trusted?}
    B -- yes --> C[Pass through]
    B -- no --> D{Is the column one data type throughout?}
    D -- no --> E[Examine every cell]
    D -- yes --> F{Does its method leave anything readable?}
    F -- yes --> E
    F -- no --> G[Replace every cell]
```

- **One data type throughout.** The application declared it for the column, or it is the whole value of at least
  `ANONYMIZATION_COLUMN_WHOLE_PERCENT` percent of the cells examined. A column whose name says what it holds
  counts, because the name applies to every cell.
- **Replace every cell.** The method is applied without examining the cell. A cell that does not look like the
  data type, such as `on file` in an `ssn` column, is replaced too.
- **Examine every cell.** Each cell is treated as one part. A column that is one data type throughout has that
  data type stated for every cell, so a mask is applied to all of them, and a cell that also holds something
  stricter is caught.
- **A sample never clears a column.** A pipeline decides a long column from some of its cells. That is enough to
  replace the column, where every cell is replaced anyway. A column the plan does not replace is examined in every
  row, so a value in a row the sample skipped is still found.
- A plan holds column names and data type ids and no cell. An application can show it to a person before any row
  is changed, and apply it to the rows a batch at a time.

### Every place is used

A classification reports at most `CLASSIFICATION_MAX_SPANS_PER_FINDING` places for a data type at a path, because
it only has to say what the data is. The anonymizer reads the pipeline's findings for each part directly, so a
value that appears a thousand times is replaced a thousand times.

### Gaps

A part with a gap may hold sensitive data that no stage saw. The profile's gap action decides what happens:

- `FAIL`, the default: the call throws `IncompleteExamination` and returns nothing.
- `REDACT_PART`: the whole part becomes `[NOT EXAMINED]`, the other parts are anonymized as usual, and the result
  lists the gaps.

Text is never passed through unexamined.

### What the result can be trusted for

- Only what the pipeline finds is hidden. A value that no stage recognizes passes through unchanged, so the
  result is as good as the pipeline and no better.
- A `Replacement` holds positions and data type ids, never text. It is safe to log, and an application can use it
  to mark the same places in the file the text was read from. The package does not read or write files.
- Nothing is logged, and no exception message includes content.

### Settings

| Setting | Default | Meaning |
| --- | --- | --- |
| `ANONYMIZATION_BATCH_PARTS` | 500 | Parts of content, or cells of a table, examined together. |
| `ANONYMIZATION_COLUMN_WHOLE_PERCENT` | 50 | Percent of a column's examined cells a data type must be the whole value of for the column to be treated as that data type in every row. |

## TODO

- Generalizing, date shifting, and keyed pseudonyms, with a mapping the application can use to restore them.
- Synthetic values from a source the application supplies.
- An optional second examination of the result that fails when anything is still found.
