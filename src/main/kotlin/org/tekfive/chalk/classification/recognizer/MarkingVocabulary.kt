package org.tekfive.chalk.classification.recognizer

/** The CUI categories and dissemination controls a marking named. Each is a word of the registry, never other text. */
class MarkingTokens(
    val categories: Set<String>,
    val controls: Set<String>,
)

/**
 * The words a CUI marking is written with: the category markings and limited dissemination controls of the
 * National Archives' CUI Registry. A marking's text is read against these lists, and only words found in them are
 * reported, so nothing else a marking line happens to hold leaves the classifier.
 *
 * A category the registry adds later is still recognized as part of a banner. It is not reported by name until it
 * is added here.
 */
object MarkingVocabulary {
    private const val SPECIFIED_PREFIX = "SP-"

    val categories: Set<String> = setOf(
        "AIV", "ADPO", "AG", "CRITAN", "ARCHR", "ASYL", "FSEC", "BATT", "BUDG", "FUND", "CVI", "CHLD", "CVIC",
        "BARG", "CMPRS", "LCOMM", "COMPT", "CCI", "CONTRACT", "SUB", "CTI", "CHRI", "CEII", "DREC", "LDNA", "DCRIT",
        "XFER", "EMGT", "CONREG", "EXPT", "EXPTR", "JURY", "FHFANPI", "TAX", "FSI", "FISA", "FISAB", "CRIT", "FNC",
        "INTEL", "LEI", "NUC", "PRVCY", "PROCURE", "PROPIN", "GENETIC", "GEO", "HLTH", "HISTP", "INF", "ISVI",
        "PRIIG", "IFNC", "ID", "INTL", "FINT", "INVENT", "INV", "SURV", "JUV", "LFNC", "PRIVILEGE", "LMI", "MERG",
        "MIL", "NPSR", "LNSL", "NNPI", "NETW", "RECCOM", "SRI", "OCCMTO", "SERV", "OPSEC", "APP", "TRACE", "RESD",
        "PERS", "PEST", "PHYS", "PRE", "PRIOR", "PSI", "MFC", "POST", "PCII", "LPROT", "RAIL", "RTR", "RWRD", "SGI",
        "SAFE", "PSEC", "SSI", "SCV", "SBIZ", "SSEL", "STAT", "ADJ", "STUD", "CONV", "TAI", "PROT", "LSCRN", "TSCA",
        "DCNI", "UCNI", "CENS", "LVIC", "IVIC", "VISA", "WATER", "WHSTL", "WIT", "WDT",
    )

    // Each way a control is written, in capitals, and the registry's banner form of it.
    private val controlForms: Map<String, String> = mapOf(
        "NOFORN" to "NOFORN",
        "NF" to "NOFORN",
        "FED ONLY" to "FED ONLY",
        "FEDCON" to "FEDCON",
        "NOCON" to "NOCON",
        "DL ONLY" to "DL ONLY",
        "RELIDO" to "RELIDO",
        "REL TO" to "REL TO",
        "DISPLAY ONLY" to "DISPLAY ONLY",
        "ATTORNEY-CLIENT" to "Attorney-Client",
        "AC" to "Attorney-Client",
        "ATTORNEY-WP" to "Attorney-WP",
        "AWP" to "Attorney-WP",
    )
    private val CONTROL = Regex("(?<![A-Z0-9-])(?:${controlForms.keys.joinToString("|")})(?![A-Z0-9-])")
    private val SEPARATOR = Regex("[/,;\\s]+")

    /** The registry words in the text of a marking. A specified category keeps its `SP-` prefix. */
    fun read(marking: String): MarkingTokens {
        val text = marking.uppercase()
        val categories = LinkedHashSet<String>()
        for (word in text.split(SEPARATOR)) {
            if (word.removePrefix(SPECIFIED_PREFIX) in MarkingVocabulary.categories) {
                categories += word
            }
        }
        val controls = LinkedHashSet<String>()
        for (match in CONTROL.findAll(text)) {
            controls += controlForms.getValue(match.value)
        }
        return MarkingTokens(categories, controls)
    }
}
