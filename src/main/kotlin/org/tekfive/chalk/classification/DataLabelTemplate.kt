package org.tekfive.chalk.classification

import org.tekfive.chalk.classification.recognizer.ContentKind
import org.tekfive.chalk.classification.recognizer.Recognizer
import org.tekfive.chalk.classification.recognizer.RecognizerKind
import org.tekfive.chalk.classification.recognizer.ScoredPattern
import org.tekfive.chalk.resource.ResourceRef
import org.jetbrains.exposed.v1.core.inList
import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType
import org.tekfive.keep.db.db

/**
 * A ready-made label an administrator can add to the system, with the recognizers that find its marking on a
 * document: a banner in a page header, a block on the first page, a legend with fixed wording.
 *
 * Nothing is added automatically. [install] creates the [DataLabel] rows for the entries chosen, and each row
 * remembers its template. A label an administrator defines directly has no template, so only a person states it.
 *
 * A banner pattern is written in capitals and turns case-insensitive matching off, because a marking is printed
 * in capitals and the same word in a sentence is not one. An entry's id is stored in the database and never
 * changes.
 */
enum class DataLabelTemplate(
    override val id: Int,
    override val displayName: String,
    val description: String,
    val recognizers: List<Recognizer>,
) : DataEnum {
    CUI(
        id = 1,
        displayName = "CUI",
        description = "Controlled Unclassified Information, as a banner, a designation block, or a portion mark " +
            "says.",
        recognizers = listOf(
            Recognizer.forMarking(
                "CUI banner",
                ContentKind.markingZones,
                ScoredPattern(
                    "With categories or controls",
                    """(?-i)(?:CUI|CONTROLLED)//(?<tokens>[A-Za-z0-9 ,/\-\[\]]{1,200})""",
                    0.9,
                ),
                ScoredPattern(
                    "After a classification",
                    """(?-i)(?:TOP SECRET|SECRET|CONFIDENTIAL|UNCLASSIFIED|U)//(?:[A-Z0-9 ,/\-]{1,100}//)?CUI""" +
                        """(?://(?<tokens>[A-Za-z0-9 ,/\-\[\]]{1,200}))?""",
                    0.9,
                ),
                ScoredPattern("CUI alone", """(?-i)CUI""", 0.85),
                ScoredPattern("Spelled out", """(?-i)CONTROLLED UNCLASSIFIED INFORMATION""", 0.85),
                ScoredPattern("CONTROLLED alone", """(?-i)CONTROLLED""", 0.5),
                // A scanner reads the capital I of a banner as a one, a lowercase L, or a bar.
                ScoredPattern(
                    "As a scanner reads it",
                    """(?-i)CU[1l|](?://(?<tokens>[A-Za-z0-9 ,/\-\[\]]{1,200}))?""",
                    0.6,
                ),
            ),
            Recognizer.forMarking(
                "CUI banner outside a marking zone",
                ContentKind.outsideMarkingZones,
                ScoredPattern(
                    "Banner",
                    """(?-i)(?:CUI(?://[A-Za-z0-9 ,/\-\[\]]{1,200})?|CONTROLLED//[A-Z0-9 ,/\-]{1,200})""",
                    0.2,
                ),
            ),
            Recognizer(
                name = "CUI designation block",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Controlled by and category",
                        """^[ \t]*Controlled by:[^\n]{1,200}\n(?:[^\n]{0,200}\n){0,3}?""" +
                            """[ \t]*CUI Categor(?:y|ies|y\(ies\))[ \t]*:""",
                        0.9,
                    ),
                    ScoredPattern(
                        "Category line",
                        """^[ \t]*CUI Categor(?:y|ies|y\(ies\))[ \t]*:[ \t]*(?<tokens>[^\n]{1,200})$""",
                        0.85,
                    ),
                    ScoredPattern(
                        "Dissemination line",
                        """^[ \t]*(?:Distribution/)?Limited Dissemination Controls?[ \t]*:[ \t]*""" +
                            """(?<tokens>[^\n]{1,200})$""",
                        0.7,
                    ),
                ),
                appliesTo = ContentKind.markingZones,
            ),
            Recognizer(
                name = "CUI portion mark",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "At the start of a line",
                        """^[ \t]*\((?-i:CUI(?://(?<tokens>[A-Z0-9 /\-]{1,60}))?)\)""",
                        0.6,
                    ),
                ),
                appliesTo = listOf(ContentKind.DOCUMENT_OPENING, ContentKind.DOCUMENT_BODY, ContentKind.TEXT),
            ),
        ),
    ),
    CLASSIFIED(
        id = 2,
        displayName = "Classified",
        description = "National security information classified Confidential, Secret, or Top Secret, as a banner " +
            "or a classification authority block says.",
        recognizers = listOf(
            Recognizer.forMarking(
                "Classification banner",
                ContentKind.markingZones,
                ScoredPattern("Top Secret", """(?-i)TOP SECRET(?://[A-Z0-9 ,/\-]{1,200})?""", 0.9),
                ScoredPattern("Secret", """(?-i)SECRET(?://[A-Z0-9 ,/\-]{1,200})?""", 0.85),
                // The word alone is left to the proprietary label: businesses print it on their own documents.
                ScoredPattern("Confidential with a control", """(?-i)CONFIDENTIAL//[A-Z0-9 ,/\-]{1,200}""", 0.85),
            ),
            Recognizer.forMarking(
                "Classification banner outside a marking zone",
                ContentKind.outsideMarkingZones,
                ScoredPattern("Banner", """(?-i)(?:TOP SECRET|SECRET)//[A-Z0-9 ,/\-]{1,200}""", 0.2),
            ),
            Recognizer(
                name = "Classification authority block",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Classified by",
                        """^[ \t]*Classified By:[^\n]{1,200}\n(?:[^\n]{0,200}\n){0,3}?""" +
                            """[ \t]*(?:Derived From|Reason|Declassify On)[ \t]*:""",
                        0.9,
                    ),
                ),
                appliesTo = ContentKind.markingZones,
            ),
        ),
    ),
    LIMITED_DISTRIBUTION(
        id = 3,
        displayName = "Limited Distribution",
        description = "A technical document whose distribution statement limits who may receive it. Statement A, " +
            "approved for public release, is not one.",
        recognizers = listOf(
            Recognizer(
                name = "Distribution statement",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Statement B to F", """\bDISTRIBUTION\s+STATEMENT\s+[B-F]\b""", 0.85),
                    ScoredPattern(
                        "Authorized to",
                        """\bDistribution\s+authorized\s+to\s+(?:U\.S\.\s+Government\s+agencies|""" +
                            """the\s+Department\s+of\s+Defense|DoD\s+Components)""",
                        0.9,
                    ),
                    ScoredPattern.forPhrase(
                        "Further dissemination",
                        "Further dissemination only as directed by",
                        0.9,
                    ),
                ),
                appliesTo = ContentKind.documentText,
            ),
        ),
    ),
    EXPORT_CONTROLLED(
        id = 4,
        displayName = "Export Controlled",
        description = "Technical data or items whose export is restricted, as an export warning or a destination " +
            "control statement says.",
        recognizers = listOf(
            Recognizer(
                name = "Export control notice",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern.forPhrase(
                        "Arms Export Control Act warning",
                        "This document contains technical data whose export is restricted by the Arms Export " +
                            "Control Act",
                        0.95,
                    ),
                    ScoredPattern.forPhrase(
                        "Destination control statement",
                        "controlled by the U.S. Government and authorized for export only to the country of " +
                            "ultimate destination",
                        0.9,
                    ),
                    ScoredPattern.forPhrase(
                        "Earlier destination control statement",
                        "were exported from the United States in accordance with the Export Administration " +
                            "Regulations",
                        0.9,
                    ),
                    ScoredPattern.forPhrase(
                        "Subject to ITAR",
                        "subject to the International Traffic in Arms Regulations",
                        0.7,
                    ),
                    ScoredPattern("ITAR or EAR controlled", """\b(?-i:ITAR|EAR)[- ](?:controlled|restricted)\b""", 0.6),
                ),
                appliesTo = ContentKind.documentText,
            ),
        ),
    ),
    PROPRIETARY(
        id = 5,
        displayName = "Proprietary",
        description = "Information its owner restricts, as a proposal legend, a data rights legend, or a " +
            "proprietary banner says.",
        recognizers = listOf(
            Recognizer(
                name = "Proposal legend",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern.forPhrase(
                        "Title page",
                        "This proposal includes data that shall not be disclosed outside the Government",
                        0.95,
                    ),
                    ScoredPattern.forPhrase(
                        "Sheet",
                        "Use or disclosure of data contained on this sheet is subject to the restriction on the " +
                            "title page of this proposal",
                        0.95,
                    ),
                ),
                appliesTo = ContentKind.documentText,
            ),
            Recognizer.forMarking(
                "Data rights legend",
                ContentKind.documentText,
                ScoredPattern(
                    "Legend title",
                    """(?-i)(?:SBIR(?:/STTR)? DATA RIGHTS|LIMITED RIGHTS|RESTRICTED RIGHTS|""" +
                        """GOVERNMENT PURPOSE RIGHTS|SPECIAL LICENSE RIGHTS)""",
                    0.85,
                ),
            ),
            Recognizer.forMarking(
                "Proprietary banner",
                ContentKind.markingZones,
                ScoredPattern(
                    "Proprietary or confidential",
                    """(?-i)(?:COMPANY |BUSINESS )?(?:PROPRIETARY|CONFIDENTIAL)""" +
                        """(?: (?:AND|&) (?:PROPRIETARY|CONFIDENTIAL))?(?: INFORMATION)?""",
                    0.6,
                ),
            ),
        ),
    ),
    LEGACY_MARKING(
        id = 6,
        displayName = "Legacy Marking",
        description = "A marking from before CUI, such as FOUO. It no longer says the information is protected, " +
            "so a person has to decide how the document is handled.",
        recognizers = listOf(
            Recognizer.forMarking(
                "Legacy marking",
                ContentKind.markingZones,
                ScoredPattern(
                    "Spelled out",
                    """(?-i)(?:(?:UNCLASSIFIED|U)//)?(?:FOR OFFICIAL USE ONLY|SENSITIVE BUT UNCLASSIFIED|""" +
                        """LAW ENFORCEMENT SENSITIVE)""",
                    0.85,
                ),
                ScoredPattern(
                    "Abbreviated after unclassified",
                    """(?-i)(?:UNCLASSIFIED|U)//(?:FOUO|SBU|LES)(?://[A-Z0-9 ,/\-]{1,100})?""",
                    0.85,
                ),
                ScoredPattern("FOUO alone", """(?-i)FOUO""", 0.7),
            ),
        ),
    ),
    ;

    private fun toDataLabel(): DataLabel {
        return DataLabel(displayName, description, template = this)
    }

    companion object : DataEnumColumnType<DataLabelTemplate>() {
        /**
         * Creates a label for each of [templates] that has none yet and returns the labels of all of them. A
         * label created earlier is returned as it is now, including a name an administrator changed.
         */
        fun install(templates: Collection<DataLabelTemplate>, actor: ResourceRef): List<DataLabel> {
            return db {
                val installed = DataLabel.findWhere(DataLabel.template inList templates).associateBy { it.template }
                val labels = mutableListOf<DataLabel>()
                for (template in templates) {
                    labels += installed[template]
                        ?: DataLabel.create(template.toDataLabel(), actor)
                }
                labels
            }
        }
    }
}
