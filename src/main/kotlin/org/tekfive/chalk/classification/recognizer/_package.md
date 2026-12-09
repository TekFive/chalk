# org.tekfive.chalk.classification.recognizer

This package describes how a data type is found in data: the expressions and word lists to look for, and the
checks that confirm a match. It holds descriptions and checks only. Running them over values is the work of the
`pipeline` package.

## Terms

| Term | Meaning | Example |
| --- | --- | --- |
| Recognizer | One way of finding a data type in a value or a field name, or a label's marking in a document. | Nine digits written `000-00-0000` |
| Pattern | A regular expression with a score. | `\b[0-9]{9}\b` at 0.05 |
| Score | How sure a match is, from 0 to 1. | 1.0 after a checksum passes |
| Validator | A check on the matched text. | Luhn for card numbers |
| Content kind | What a piece of content is, as the application that hands it over knows it. | Field, page header, table cell |

## Code

| Type (File) | Responsibility |
| --- | --- |
| `Recognizer`, `RecognizerKind`, `ScoredPattern` (Recognizer.kt) | A recognizer and its patterns. Both can be written to JSON and read back. |
| `ContentKind` (ContentKind.kt) | The fixed list of content kinds, which have a field name, which a model reads, and which are marking zones. |
| `MarkingVocabulary`, `MarkingTokens` (MarkingVocabulary.kt) | The category markings and dissemination controls of the CUI Registry, and the reading of a marking's text against them. |
| `Validator`, `ValidationOutcome` (Validator.kt) | The checks a recognizer can name, and their three results. |
| `LuhnChecksum`, `NpiChecksum`, `SsnRules`, `IbanChecksum`, `IbanCountryFormats`, `Base58Check`, `IpParse`, `NhsChecksum`, `AbaChecksum`, `MacRules`, `DeaChecksum` | The checks themselves, one file each. |

This package has no tables.

## Architecture

### Four kinds of recognizer

| Kind | Looks at | Matches |
| --- | --- | --- |
| Pattern | The value | Each of its expressions |
| Deny list | The value | Any of its terms as a whole word or phrase |
| Field name | The field's name, and the name of what holds it | Each of its expressions. A match classifies the whole value. |
| Marking | Each line of the text | Each of its expressions, from the first character of a line to its last. It states a label. |

- `Recognizer.forFieldName` builds a field-name recognizer from expressions, all at a score of 0.6.
- **A field name is read as words.** `patient.homePhone` is read as `patient home phone`: the last part of the
  path, after the part before it, in lowercase with one space between words. An expression matches from the start
  of a word, so `uri` is not found inside `security`.
- **The field's own name is tried first.** There `^` and `$` are the ends of that name, and a lookbehind can see
  the holder's name, so `name` under `bank` is not taken for a person. An expression that does not match there is
  tried across both names, so `patient.?id` finds the field `id` of `patient`. A match in the holder's name alone
  says nothing about the field.
- **A validator that proves nothing only rules out.** A nine-digit number passes the routing-number checksum one
  time in ten, so passing leaves the pattern's score as it was and a context term has to do the rest. The same
  holds for the SSN rules, which also rule out a number that begins with 9: it is a taxpayer identification number.
- `Recognizer.forMarking` builds a marking recognizer for the kinds of content it is given.
- `ScoredPattern.forPhrase` builds a pattern that finds a phrase whatever white space separates its words, for a
  legend whose lines wrap differently from one document to the next.

### Markings

A marking recognizer exists because a banner is a line by itself. A pattern recognizer would also find `CUI` in
the sentence "handling of CUI is described below".

- **A line is tidied before it is matched.** The spaces around it are dropped, runs of spaces become one, and the
  spaces around a slash are removed, so `CUI  //  SP-CTI` reads as `CUI//SP-CTI`.
- **A line over 300 characters is not read.** It is a sentence, not a banner.
- **Only a label has marking recognizers.** A data type cannot, and a label cannot have a field-name recognizer.
- **A pattern that reads words before the value names the value.** `MRN: 00482913` is matched whole, so the
  context is part of the match. The group named `value` holds `00482913`, which is what an application is handed
  when it asks for the found text. A pattern without the group is its own value.
- **What a marking names is read against the registry.** A group named `tokens` in a label's pattern holds the
  categories and controls. `MarkingVocabulary.read` returns the ones that are words of the CUI Registry, such as
  `SP-CTI` or `NOFORN`, and nothing else, so no other text of the line leaves the classifier.
- **The vocabulary is in code, not in a published version.** A category the registry adds later is still part of a
  banner that matches. It is reported by name once it is added to the list.

### Content kinds

An application says what each piece of content is when it hands it over. A recognizer lists the kinds it reads in
`appliesTo`, and an empty list means every kind.

| Kind | What it is | Has a field name | Read by models |
| --- | --- | --- | --- |
| Field | A named value of a record | Yes | Yes |
| Text | Text with no known structure | No | Yes |
| Table cell | One cell, under its column's name | Yes | Yes |
| Document property | A property stored with a file | Yes | No |
| Document header | Text repeated at the top of a page | No | No |
| Document footer | Text repeated at the bottom of a page | No | No |
| Document opening | A block of the cover or first page | No | Yes |
| Document body | A block after the opening | No | Yes |

- **Field name.** A field-name recognizer reads only kinds that have one, and only those kinds take context terms
  from their path. The path of a document block is a position, such as `p12.b3`, and says nothing about its text.
- **Read by models.** A language model is sent only content that can hold sentences.
- **The library does not divide documents.** The application decides what the header, the opening, and a block
  are. A kind is a statement the application makes, and the library believes it.

### What a validator decides

| Result | Meaning | Effect on the match |
| --- | --- | --- |
| Valid | The text passes a check random text would fail. | Its score becomes 1. |
| Invalid | The text cannot be a value of the data type. | It is dropped. |
| Not applicable | Nothing is wrong, but nothing is proven. | Its score stays the pattern's. |

Some validators can only rule a match out. The SSN, IP address and MAC address checks never return valid.

### Recognizers are data

A recognizer holds no code. It names its validator, so a recognizer can be stored as JSON inside a published
pipeline version and run unchanged later. A validator's behavior must therefore stay the same once it is in use.

### Origin

Many expressions and several validators come from Microsoft Presidio. `NOTICE` in the repository root carries its
license.
