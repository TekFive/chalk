# org.tekfive.chalk.anonymization

This package hides sensitive data in content before the content goes somewhere the original may not, such as a
language model, a test system, or a person outside the organization. The application says which kinds of data to
hide and how. The package finds them with a classification pipeline and returns the content with each one replaced.

It works on both shapes of content a pipeline reads: the fields of a record, where a value is hidden whole, and
running text, where a value is replaced inside a sentence and the words around it stay.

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

## Code

| Type (File) | Responsibility |
| --- | --- |
| `Anonymizer`, `IncompleteExamination` (Anonymizer.kt) | Examines content with a pipeline and applies a profile to every part. Fails or redacts a part that has a gap. |
| `AnonymizationMethod`, `MethodContext` (AnonymizationMethod.kt) | The fixed list of methods and what each does to a value. |
| `AnonymizationProfile`, `Treatment`, `GapAction` (AnonymizationProfile.kt) | Which method each data type gets, and what happens to a part with a gap. |
| `Anonymized`, `AnonymizedPart`, `Replacement` (Anonymized.kt) | The rewritten parts and where each replacement was made. |
| `PartRewriter`, `Found`, `Stretch` (PartRewriter.kt) | Decides what to replace in one part from the pipeline's findings, and replaces it. |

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

## TODO

- Generalizing, date shifting, and keyed pseudonyms, with a mapping the application can use to restore them.
- Synthetic values from a source the application supplies.
- Tables: one decision per column, applied to every row.
- An optional second examination of the result that fails when anything is still found.
