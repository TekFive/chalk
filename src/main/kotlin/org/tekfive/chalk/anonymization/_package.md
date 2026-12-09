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
| Pseudonym | A made-up token that stands for one value and is the same every time that value is met. | `Person-7F3A9C21` |
| Key | The secret every pseudonym and every moved date is derived from. The application supplies it. | |
| Scope | What a piece of content belongs to, as the application names it. Dates move together within one. | One patient, one document |
| Mapping | The originals behind the replacements of one or more calls, kept in memory so they can be put back. | |
| Value type | What a value must still be afterward, as the application's schema says. | A `visits` column holds numbers |
| Table plan | One decision per column of a table, made once and applied to every row. | Replace every `ssn` cell, examine every `notes` cell |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `Anonymizer`, `IncompleteExamination` (Anonymizer.kt) | Examines content with a pipeline and applies a profile to every part. Fails or redacts a part that has a gap. |
| `AnonymizationMethod`, `MethodContext` (AnonymizationMethod.kt) | The fixed list of methods and what each does to a value. |
| `AnonymizationKey` (AnonymizationKey.kt) | Derives a pseudonym's token and a date's move from the application's key. |
| `AnonymizationMapping`, `MappedValue`, `StoredMapping` (AnonymizationMapping.kt) | The originals behind restorable replacements, restoring them in other text, and an encrypted copy for storage. |
| `AnonymizationRecorder`, `AnonymizationSummary`, `RestoreSummary` (AnonymizationRecorder.kt) | Where an application receives a count of what each call replaced or restored. |
| `SyntheticValueSource`, `SyntheticRequest`, `ValueShape`, `LetterCase` (SyntheticValueSource.kt) | The interface an application implements to supply made-up values such as names, and what it is told about each original. |
| `ReservedValues` (ReservedValues.kt) | Made-up identifiers from ranges that belong to nobody. |
| `Replacer`, `Call` (Replacer.kt) | Applies a method to one value, counts it, and adds it to the call's mapping. |
| `DateText` (DateText.kt) | Reads a date in the form it was written and writes one back the same way. |
| `AnonymizationProfile`, `Treatment`, `GapAction` (AnonymizationProfile.kt) | Which method each data type gets, and what happens to a part with a gap. |
| `ValueType` (ValueType.kt) | The types a value can be required to stay. |
| `Anonymized`, `AnonymizedPart`, `Replacement`, `AnonymizedTable` (Anonymized.kt) | The rewritten parts or table and where each replacement was made. |
| `TablePlan`, `ColumnPlan`, `ColumnAction` (TablePlan.kt) | The decision for each column of a table. |
| `PartRewriter`, `Found`, `Stretch` (PartRewriter.kt) | Decides what to replace in one part from the pipeline's findings, and replaces it. |
| `TableAnonymizer` (TableAnonymizer.kt) | Makes a table plan and applies it to rows. |

## Architecture

### Methods

| Method | What it leaves | Example | Can be restored |
| --- | --- | --- | --- |
| `Remove` | Nothing. The field is absent from the result. Whole values only. | `ssn` is no longer a field | no |
| `Redact` | A placeholder that names the data type, or one the application chose. | `[US SSN]` | no |
| `Pseudonym` | A token that is the same for the same value and different for different ones. | `Person-7F3A9C21` | yes |
| `Synthetic` | A made-up value that reads like a real one. | `Imani Okafor` becomes `Dana Brooks` | yes |
| `Shift` | A date moved by a hidden number of days, in the form it was written. | `03/12/2027` becomes `02/27/2027` | no |
| `YearOnly` | The year of a date. | `03/14/1984` becomes `1984` | no |
| `Band` | The band a number falls in, with one band for everything from a top value up. | `67` becomes `60-69`, `93` becomes `90+` | no |
| `Mask` | The first or last few letters and digits, with the rest shown as `*`. | `****-****-****-1234`, `981**` | no |
| `Keep` | The value as it is. | | |

The table is in order of strictness, strictest first. Strictness decides between methods that apply to the same
text.

- `Shift` and `YearOnly` redact a value they cannot read as a date. Dates are read in ISO form, as numbers with
  slashes or hyphens, and with the month written out in English.
- A date in numbers such as `03/04/2027` can be read two ways. `Shift(isDayFirst = ...)` says which. Left out,
  the dates decide:

| Where the date is | How it is read |
| --- | --- |
| Its first number is above 12, as in `13/01/2027` | Day first. It has no other reading. |
| A table column with a date that can only be day first, and none that can only be month first | Day first, in every row |
| A table column with a date that can only be month first, and none that can only be day first | Month first, in every row |
| Anywhere else | Month first |

  A column's order is worked out when its plan is made, from every cell of the table the plan is made from, and
  is in `ColumnPlan.isDayFirst`. A column whose days are all 12 or under says nothing, and neither does a record
  or free text, so an application that knows the order states it on the method.
- `Pseudonym`, `Synthetic`, and `Shift` need a key and fail when the anonymizer is made without one.

### One key, the same replacement every time

```mermaid
flowchart LR
    A[Value] --> B[Standard form by the data type's normalization rule]
    B --> C[Keyed hash with the data type's id]
    C --> D[Token]
```

- A pseudonym is computed, not looked up. The same value gets the same token in every call, document, and
  table, with nothing stored, and `John Smith` and `JOHN SMITH` get the same one because both have the same
  standard form.
- The application passes the key in as a Tink `PrfSet`. The library never reads a key from a setting. The key
  protects the originals as an encryption key would, so it belongs in a keyset of its own.
- A token has `ANONYMIZATION_PSEUDONYM_CHARACTERS` hexadecimal characters, 8 by default. Two different values can
  share a token by chance, and the chance grows with the number of values. A mapping notices this and does not
  restore such a token.
- A date's move is derived from the key and the scope. Every date in one scope moves by the same number of
  days, so the time between two events of one person stays true. A table plan names the column that holds each
  row's scope.

### Synthetic values

```mermaid
flowchart TD
    A[A value to replace] --> B{Does the application's source make one?}
    B -- yes --> D{Is it accepted?}
    B -- no --> C{Does the library have a reserved range for the data type?}
    C -- yes --> D
    C -- no --> F[Pseudonym]
    D -- yes --> E[Use it]
    D -- no, attempts left --> B
    D -- no, none left --> F
```

- **The application supplies names.** The library ships no list of names and adds no dependency for them. An
  application implements `SyntheticValueSource` and passes it to the anonymizer.
- **A source never sees an original.** It is given the data type, a seed derived from the key and the original,
  the attempt number, and the original's shape: its length, word count, letter case, and a pattern such as
  `999-99-9999`. The same original gives the same seed every time, so a source that chooses by the seed gives one
  person the same name everywhere.
- **A value is turned down** when it is blank, equal to the original, not digits where a number is needed, or
  already standing for another original in the call's mapping. The source is asked again, up to
  `ANONYMIZATION_SYNTHETIC_ATTEMPTS` times, and then the original gets a pseudonym.
- **Identifiers come from reserved ranges.** A made-up value can belong to a real person by chance. That is
  accepted for a name and not for an identifier, so the library makes these itself:

| Data type | Where the values come from |
| --- | --- |
| US Social Security number | Area 900 to 999, which is never issued, with a group from 10 to 49, which is not a tax ID number either. |
| Phone number | 555-0100 to 555-0199, kept for made-up numbers in every North American area code. |
| Email address, URL | `example.com`, reserved for examples. |
| IP address | The three networks reserved for documentation. |
| UK NHS number | Numbers that begin 999, which are kept for test data and never issued. |

  The identifiers below have no range set aside for made-up values. The library uses ranges nobody issues from
  today. The body that runs each one could open its range later, which would make a made-up value a real one:

| Data type | Where the values come from | Why nobody has one |
| --- | --- | --- |
| Payment card number | Numbers that begin 99, as long as the original. | A card that begins 9 names a country next, and no country has a code from 900 up. No test range exists for cards, and the register of issuers is not public. |
| US bank routing number | First two digits 13 to 20, 33 to 39, 73 to 79, or 81 to 89. | The routing number policy holds them back for future use. |
| US National Provider Identifier | A first digit of 9. | Identifiers are issued with a first digit of 1 or 2. |

- **A number with a check digit still passes its checksum.** The library gives it the check digit its own
  validator accepts.
- **A made-up number is not always found again.** The recognizers look for card numbers and provider identifiers
  by the digits real ones begin with, and rule out Social Security numbers that are never issued. Examining
  anonymized content again does not report these values.
- **IBANs, DEA numbers, and Bitcoin addresses get a pseudonym.** No range of them is safe to make values from.

  A source that returns a value for one of these data types is used first, so a source should return null for
  them.
- Without a mapping, nothing remembers which made-up values were given out, so two originals can get the same
  one from a source with few to choose from.

### Restoring

`AnonymizationMapping` holds the original of each replacement that stands for one value: a pseudonym or a
synthetic value. The
application creates one, hands it to the calls whose results it will want to turn back, and decides how long to
keep it.

```mermaid
sequenceDiagram
    participant App as Application
    participant A as Anonymizer
    participant M as Mapping
    participant X as Model or other system
    App->>A: anonymize(message, mapping)
    A->>M: token and original
    A-->>App: message with tokens
    App->>X: message with tokens
    X-->>App: answer with tokens
    App->>M: restore(answer)
    M-->>App: answer with originals
```

- A restore replaces a token wherever it appears, whatever its letter case, so it works on text that was never
  anonymized, such as a model's answer. A token inside a longer word or number is left alone.
- A token the other system reworded or shortened is not found. Tokens survive a round trip better than values
  that read like real ones.
- The mapping is as sensitive as the content was. It is never logged, and its text form shows a count only.
- `seal` encrypts a mapping with a key the application passes in, for storage or another process. `open` reads
  it back. With neither, nothing about an anonymization is ever stored.
- Placeholders, masks, years, and moved dates stand for many originals and are not kept.

### Recording

An application that passes an `AnonymizationRecorder` receives a summary after each anonymization and each
restore: how many values, by data type, and no content. A restore puts sensitive data back, so it is the event a
history most needs.

The package does not depend on the audit ledger. An application that keeps its own history writes a recorder for
it. One that uses the ledger passes `AnonymizationEvents` from `org.tekfive.chalk.audit.event`, which writes each
summary to the event chain.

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
- `Keep` and `Remove` leave a valid value of any type. `Shift` and `YearOnly` leave a date. `Pseudonym` and
  `Synthetic` leave a number made of digits, and `Band` leaves the lowest number of the band. `Redact` and `Mask`
  leave only text.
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
| `ANONYMIZATION_PSEUDONYM_CHARACTERS` | 8 | Hexadecimal characters in a pseudonym's token. |
| `ANONYMIZATION_SYNTHETIC_ATTEMPTS` | 5 | Times a synthetic value is asked for before the original gets a pseudonym. |
| `ANONYMIZATION_COLUMN_WHOLE_PERCENT` | 50 | Percent of a column's examined cells a data type must be the whole value of for the column to be treated as that data type in every row. |

## TODO

- An optional second examination of the result that fails when anything is still found.
