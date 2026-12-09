package org.tekfive.chalk.classification

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.classification.recognizer.Recognizer
import org.tekfive.chalk.classification.recognizer.RecognizerKind
import org.tekfive.chalk.classification.recognizer.ScoredPattern
import org.tekfive.chalk.classification.recognizer.Validator
import org.jetbrains.exposed.v1.core.inList
import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType
import org.tekfive.keep.db.db

/** The name of a month, in full or shortened. */
private const val MONTH_NAME = "(?:Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|June?|July?|Aug(?:ust)?|" +
    "Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)"

/** Things that have a name and are not people, as the word before `name` in a field's name. */
private const val NAMED_THINGS = "bank|company|organization|organisation|vendor|supplier|employer|facility|" +
    "hospital|clinic|practice|pharmacy|plan|insurer|payer|product|drug|medication|device|file|host|domain|" +
    "table|column|field|test|service|event|group|project|program"

/**
 * A ready-made data type an administrator can add to the system. Each entry carries the name, description,
 * searchable setting and normalization rule the data type starts with, and the recognizers that find it in data.
 *
 * Nothing is added automatically. [install] creates the [DataType] rows for the entries chosen, and each row
 * remembers its template. A data type an administrator defines directly has no template and so no recognizers.
 *
 * An entry's id is stored in the database and never changes. A new entry takes the next unused id, wherever it
 * is placed in the list.
 */
enum class DataTypeTemplate(
    override val id: Int,
    override val displayName: String,
    val description: String,
    val category: DataCategory,
    val searchable: Boolean,
    val normalizationRule: NormalizationRule,
    /**
     * Words that make a match more likely when they appear in the field name or just before the match, such as
     * "ssn" before nine digits.
     */
    val contextTerms: List<String> = emptyList(),
    /**
     * Words that rule a match out when they appear in the field name or just before the match, such as "version"
     * before four numbers that would otherwise read as an IP address. A field-name match is not affected.
     */
    val counterTerms: List<String> = emptyList(),
    val recognizers: List<Recognizer> = emptyList(),
) : DataEnum {
    // Found in any kind of system
    CREDIT_CARD(
        id = 1,
        displayName = "Credit Card",
        description = "A credit card number, 12 to 19 digits.",
        category = DataCategory.FINANCIAL,
        searchable = true,
        normalizationRule = NormalizationRule.DIGITS,
        contextTerms = listOf(
            "credit", "card", "visa", "mastercard", "cc", "amex", "discover", "jcb", "diners", "maestro",
            "instapayment",
        ),
        recognizers = listOf(
            Recognizer(
                name = "CreditCardRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "All Credit Cards (weak)",
                        """\b(?!1\d{12}(?!\d))((4\d{3})|(5[0-5]\d{2})|(6\d{3})|(1\d{3})|(3\d{3}))[- ]?(\d{3,4})[-""" +
                            """ ]?(\d{3,4})[- ]?(\d{3,5})\b""",
                        0.3,
                    ),
                ),
                validator = Validator.LUHN,
            ),
        ),
    ),

    CRYPTO(
        id = 2,
        displayName = "Crypto Wallet",
        description = "A crypto wallet address.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("wallet", "btc", "bitcoin", "crypto"),
        recognizers = listOf(
            Recognizer(
                name = "CryptoRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Crypto (Medium)", "(bc1|[13])[a-zA-HJ-NP-Z0-9]{25,59}", 0.5),
                ),
                validator = Validator.BASE58_CHECK,
            ),
            Recognizer.forFieldName(
                "Crypto Wallet field name",
                "crypto", "wallet", "wallet.?address", "ethereum", "bitcoin", "blockchain",
            ),
        ),
    ),

    DATE_TIME(
        id = 3,
        displayName = "Date/Time",
        description = "Absolute or relative dates, periods, or times smaller than a day.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.ISO_DATE,
        contextTerms = listOf("date", "birthday"),
        recognizers = listOf(
            Recognizer(
                name = "DateRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Datetime (yyyy-mm-ddThh:mm[:ss[.f]] with timezone)",
                        """\b(?:(\d{4}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\d|3[01])T[0-2]\d:[0-5]\d:[0-5]\d\.\d+""" +
                            """([+-][0-2]\d:[0-5]\d|Z))|(\d{4}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\d|3[01])T[0-2]\d:""" +
                            """[0-5]\d:[0-5]\d([+-][0-2]\d:[0-5]\d|Z))|(\d{4}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\d|""" +
                            """3[01])T[0-2]\d:[0-5]\d([+-][0-2]\d:[0-5]\d|Z)))\b""",
                        0.8,
                    ),
                    ScoredPattern(
                        "mm/dd/yyyy or mm/dd/yy",
                        """\b(([1-9]|0[1-9]|1[0-2])/([1-9]|0[1-9]|[1-2][0-9]|3[0-1])/(\d{4}|\d{2}))\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "dd/mm/yyyy or dd/mm/yy",
                        """\b(([1-9]|0[1-9]|[1-2][0-9]|3[0-1])/([1-9]|0[1-9]|1[0-2])/(\d{4}|\d{2}))\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "yyyy/mm/dd",
                        """\b(\d{4}/([1-9]|0[1-9]|1[0-2])/([1-9]|0[1-9]|[1-2][0-9]|3[0-1]))\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "mm-dd-yyyy",
                        """\b(([1-9]|0[1-9]|1[0-2])-([1-9]|0[1-9]|[1-2][0-9]|3[0-1])-\d{4})\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "dd-mm-yyyy",
                        """\b(([1-9]|0[1-9]|[1-2][0-9]|3[0-1])-([1-9]|0[1-9]|1[0-2])-\d{4})\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "yyyy-mm-dd",
                        """\b(\d{4}-([1-9]|0[1-9]|1[0-2])-([1-9]|0[1-9]|[1-2][0-9]|3[0-1]))\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "dd.mm.yyyy or dd.mm.yy",
                        """(?<![0-9]\.)\b(([1-9]|0[1-9]|[1-2][0-9]|3[0-1])\.([1-9]|0[1-9]|1[0-2])\.""" +
                            """(\d{4}|\d{2}))\b(?!\.[0-9])""",
                        0.6,
                    ),
                    ScoredPattern(
                        "dd-MMM-yyyy or dd-MMM-yy",
                        """\b(([1-9]|0[1-9]|[1-2][0-9]|3[0-1])-(JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC)-""" +
                            """(\d{4}|\d{2}))\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "MMM-yyyy or MMM-yy",
                        """\b((JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC)-(\d{4}|\d{2}))\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "dd-MMM or dd-MMM",
                        """\b(([1-9]|0[1-9]|[1-2][0-9]|3[0-1])-(JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC))\b""",
                        0.6,
                    ),
                    ScoredPattern("mm/yyyy or m/yyyy", """\b(([1-9]|0[1-9]|1[0-2])/\d{4})\b""", 0.2),
                    ScoredPattern("mm/yy or m/yy", """\b(([1-9]|0[1-9]|1[0-2])/\d{2})\b""", 0.1),
                    ScoredPattern(
                        "Month d, yyyy",
                        """\b$MONTH_NAME\.? (?:[1-9]|[12][0-9]|3[01])(?:st|nd|rd|th)?,? \d{4}\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "d Month yyyy",
                        """\b(?:0?[1-9]|[12][0-9]|3[01])(?:st|nd|rd|th)? $MONTH_NAME\.?,? \d{4}\b""",
                        0.6,
                    ),
                    ScoredPattern("Month yyyy", """\b$MONTH_NAME\.? (?:19|20)\d{2}\b""", 0.5),
                    ScoredPattern(
                        "Time of day with AM or PM",
                        """(?<![:\w])(?:0?[1-9]|1[0-2])(?::[0-5][0-9]){0,2} ?[AP]\.?M\b\.?""",
                        0.6,
                    ),
                    ScoredPattern(
                        "Time of day on a 24-hour clock",
                        """(?<![:\w.])(?:[01][0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9])?(?![:\w]|\.[0-9])""",
                        0.5,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "Date/Time field name",
                "date", "dob", "birth", "admission", "discharge", "encounter.?date",
            ),
        ),
    ),

    EMAIL_ADDRESS(
        id = 4,
        displayName = "Email Address",
        description = "An email address identifying a mailbox.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EMAIL,
        contextTerms = listOf("email"),
        recognizers = listOf(
            Recognizer(
                name = "EmailRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Email (Medium)",
                        """\b((([!#$%&'*+\-/=?^_`{|}~\w])|([!#$%&'*+\-/=?^_`{|}~\w][!#$%&'*+\-/=?^_`{|}~\.\w]{0,}""" +
                            """[!#$%&'*+\-/=?^_`{|}~\w]))[@]\w+(?:-+\w+)*(?:\.\w+(?:-+\w+)*)+)\b""",
                        0.5,
                    ),
                ),
            ),
            Recognizer(
                name = "EmailAddressAnyTldRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """\b[\w.+%-]+@[\w-]+(?:\.[\w-]+)+\b""", 0.6),
                ),
            ),
            Recognizer.forFieldName("Email Address field name", "e.?mail", "e.?mail.?address"),
        ),
    ),

    IBAN_CODE(
        id = 5,
        displayName = "IBAN",
        description = "International Bank Account Number for cross-border bank accounts.",
        category = DataCategory.FINANCIAL,
        searchable = true,
        normalizationRule = NormalizationRule.IDENTIFIER_FOLD,
        contextTerms = listOf("iban", "bank", "transaction"),
        recognizers = listOf(
            Recognizer(
                name = "IbanRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "IBAN Generic",
                        "(?-i)(?<![A-Z0-9])([A-Z]{2}[0-9]{2}(?:[ -]?[A-Z0-9]{4}){2,6})((?:[ -]?[A-Z0-9]{4})?)((" +
                            "?:[ -]?[A-Z0-9]{1,3})?)(?![A-Z0-9])",
                        0.5,
                    ),
                ),
                validator = Validator.IBAN_MOD97,
            ),
        ),
    ),

    MONEY(
        id = 6,
        displayName = "Money",
        description = "A monetary amount, currency value, price, cost, charge, balance, or payment amount.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Money field name",
                "money", "amount", "currency", "price", "cost", "charge", "balance", "payment",
            ),
        ),
    ),

    ANONYMIZED(
        id = 7,
        displayName = "Anonymized",
        description = "Data that has been anonymized or synthesized so the original information type is no longer exp" +
            "osed.",
        category = DataCategory.OTHER,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IP_ADDRESS(
        id = 8,
        displayName = "IP Address",
        description = "An IPv4 or IPv6 Internet Protocol address.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("ip", "ipv4", "ipv6"),
        counterTerms = listOf("version", "release", "build", "firmware"),
        recognizers = listOf(
            Recognizer(
                name = "IpRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "IPv4_mapped",
                        """(?<![\w:])::(?:ffff(?::0{1,4})?:)?(?:(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.){3}(?:""" +
                            """25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)(?:/(?:12[0-8]|1[01]\d|[1-9]?\d))?\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "IPv4_embedded",
                        """(?<![\w:])(?:(?:[0-9A-Fa-f]{1,4}:){1,5}:(?:[0-9A-Fa-f]{1,4}:){0,4}|(?:[0-9A-Fa-f]{""" +
                            """1,4}:){6})(?:(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.){3}(?:25[0-5]|2[0-4][0-9]|""" +
                            """[01]?[0-9][0-9]?)(?:/(?:12[0-8]|1[01]\d|[1-9]?\d))?\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "IPv4",
                        """\b(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]""" +
                            """?)\.(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-""" +
                            """9]?)(?:/(?:[0-2]?\d|3[0-2]))?\b""",
                        0.6,
                    ),
                    ScoredPattern(
                        "IPv6",
                        """(?<![\w:])(?:(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,7}:|:(?:""" +
                            ":[0-9A-Fa-f]{1,4}){1,7}|(?:[0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4" +
                            "}:){1,5}(?::[0-9A-Fa-f]{1,4}){1,2}|(?:[0-9A-Fa-f]{1,4}:){1,4}(?::[0-9A-Fa-f]{1,4}){1,3" +
                            "}|(?:[0-9A-Fa-f]{1,4}:){1,3}(?::[0-9A-Fa-f]{1,4}){1,4}|(?:[0-9A-Fa-f]{1,4}:){1,2}(?::[" +
                            "0-9A-Fa-f]{1,4}){1,5}|[0-9A-Fa-f]{1,4}:(?::[0-9A-Fa-f]{1,4}){1,6}|:(?::[0-9A-Fa-f]{1,4" +
                            """}){1,6})(?:%[0-9a-zA-Z]+)?(?:/(?:12[0-8]|1[01]\d|[1-9]?\d))?(?![\w:]|\.\d)""",
                        0.6,
                    ),
                    ScoredPattern(
                        "IPv6_unspecified",
                        """(?<![\w:])::(?:/(?:12[0-8]|1[01]\d|[1-9]?\d))?(?![\w:])""",
                        0.1,
                    ),
                ),
                validator = Validator.IP_PARSE,
            ),
            Recognizer.forFieldName("IP Address field name", "ip.?address", "ipv4", "ipv6"),
        ),
    ),

    MAC_ADDRESS(
        id = 9,
        displayName = "MAC Address",
        description = "A Media Access Control address for a network interface.",
        category = DataCategory.TECHNICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("mac", "mac address", "hardware address", "physical address", "ethernet"),
        recognizers = listOf(
            Recognizer(
                name = "MacAddressRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "MAC_COLON_OR_HYPHEN",
                        """\b[0-9A-Fa-f]{2}([:-])(?:[0-9A-Fa-f]{2}\1){4}[0-9A-Fa-f]{2}\b""",
                        0.6,
                    ),
                    ScoredPattern("MAC_CISCO_DOT", """\b[0-9A-Fa-f]{4}\.[0-9A-Fa-f]{4}\.[0-9A-Fa-f]{4}\b""", 0.6),
                ),
                validator = Validator.MAC_RULES,
            ),
            Recognizer.forFieldName("MAC Address field name", "mac.?address"),
        ),
    ),

    NRP(
        id = 10,
        displayName = "Nationality/Religion/Politics",
        description = "A person's nationality, religious, or political group.",
        category = DataCategory.DEMOGRAPHIC,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    LOCATION(
        id = 11,
        displayName = "Location",
        description = "A geographic or political location.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Location field name",
                "address", "street", "city", "county", "zip", "postal", "location", "geo",
            ),
        ),
    ),

    PERSON(
        id = 12,
        displayName = "Person",
        description = "A full person name.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.NAME_FOLD,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Person field name",
                "patient.?name", "first.?name", "middle.?name", "last.?name", "full.?name", "contact.?person",
                """author\b""",
                // A field called name holds a person's name unless what it belongs to is plainly not a person.
                """(?<!\b(?:$NAMED_THINGS) )name$""",
            ),
        ),
    ),

    PHONE_NUMBER(
        id = 13,
        displayName = "Phone Number",
        description = "A telephone number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.PHONE,
        contextTerms = listOf("phone", "telephone", "cell", "cellphone", "mobile", "call", "fax", "voicemail"),
        recognizers = listOf(
            Recognizer(
                name = "PhoneRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "US or Canada (weak)",
                        """(?<![0-9])(?:\+?1[-. ]?)?\(?[2-9][0-9]{2}\)?[-. ]?[2-9][0-9]{2}[-. ]?[0-9]{4}(?![0-9])""",
                        0.4,
                    ),
                    ScoredPattern(
                        "US or Canada with country code",
                        """(?<![0-9+])\+1[-. ]?\(?[2-9][0-9]{2}\)?[-. ]?[2-9][0-9]{2}[-. ]?[0-9]{4}(?![0-9])""",
                        0.6,
                    ),
                    ScoredPattern(
                        "US or Canada with area code in parentheses",
                        """(?<![0-9(])\([2-9][0-9]{2}\) ?[2-9][0-9]{2}[-. ][0-9]{4}(?![0-9])""",
                        0.6,
                    ),
                    ScoredPattern(
                        "US or Canada with dashes or periods",
                        """(?<![0-9.-])[2-9][0-9]{2}([-.])[2-9][0-9]{2}\1[0-9]{4}(?![0-9]|[.-][0-9])""",
                        0.5,
                    ),
                ),
            ),
            Recognizer.forFieldName("Phone Number field name", "phone", "telephone", "mobile", "cell", """fax\b"""),
        ),
    ),

    MEDICAL_LICENSE(
        id = 14,
        displayName = "Medical License",
        description = "A common medical license number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("medical", "certificate", "DEA"),
        recognizers = listOf(
            Recognizer(
                name = "MedicalLicenseRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "USA DEA Certificate Number (weak)",
                        """[abcdefghjklmprstuxABCDEFGHJKLMPRSTUX]{1}[a-zA-Z]{1}\d{7}|[abcdefghjklmprstuxABCDEFGHJ""" +
                            """KLMPRSTUX]{1}9\d{7}""",
                        0.4,
                    ),
                ),
                validator = Validator.DEA_CHECKSUM,
            ),
            Recognizer.forFieldName(
                "Medical License field name",
                "medical.?license", "clinician.?license", "provider.?license",
            ),
        ),
    ),

    URL(
        id = 15,
        displayName = "URL",
        description = "A Uniform Resource Locator identifying a resource on the Internet.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("url", "website", "link"),
        recognizers = listOf(
            Recognizer(
                name = "UrlRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Standard Url",
                        """(?i)(?:https?://)((www\d{0,3}[.])?[a-z0-9.\-]{1,253}[.](?:(?:com)|(?:edu)|(?:gov)|(?:i""" +
                            "nt)|(?:mil)|(?:net)|(?:onl)|(?:org)|(?:pro)|(?:red)|(?:tel)|(?:uno)|(?:xxx)|(?:academy" +
                            ")|(?:accountant)|(?:accountants)|(?:actor)|(?:adult)|(?:africa)|(?:agency)|(?:airforce" +
                            ")|(?:apartments)|(?:app)|(?:archi)|(?:army)|(?:art)|(?:asia)|(?:associates)|(?:attorne" +
                            "y)|(?:auction)|(?:audio)|(?:auto)|(?:autos)|(?:baby)|(?:band)|(?:bar)|(?:bargains)|(?:" +
                            "beer)|(?:berlin)|(?:best)|(?:bet)|(?:bid)|(?:bike)|(?:bio)|(?:black)|(?:blackfriday)|(" +
                            "?:blog)|(?:blue)|(?:boats)|(?:bond)|(?:boo)|(?:boston)|(?:bot)|(?:boutique)|(?:build)|" +
                            "(?:builders)|(?:business)|(?:buzz)|(?:cab)|(?:cafe)|(?:cam)|(?:camera)|(?:camp)|(?:cap" +
                            "ital)|(?:car)|(?:cards)|(?:care)|(?:careers)|(?:cars)|(?:casa)|(?:cash)|(?:casino)|(?:" +
                            "catering)|(?:center)|(?:ceo)|(?:cfd)|(?:charity)|(?:chat)|(?:cheap)|(?:christmas)|(?:c" +
                            "hurch)|(?:city)|(?:claims)|(?:cleaning)|(?:click)|(?:clinic)|(?:clothing)|(?:cloud)|(?" +
                            ":club)|(?:codes)|(?:coffee)|(?:college)|(?:com)|(?:community)|(?:company)|(?:computer)" +
                            "|(?:condos)|(?:construction)|(?:consulting)|(?:contact)|(?:contractors)|(?:cooking)|(?" +
                            ":cool)|(?:coupons)|(?:courses)|(?:credit)|(?:creditcard)|(?:cricket)|(?:cruises)|(?:cy" +
                            "ou)|(?:dad)|(?:dance)|(?:date)|(?:dating)|(?:day)|(?:degree)|(?:delivery)|(?:democrat)" +
                            "|(?:dental)|(?:dentist)|(?:desi)|(?:design)|(?:dev)|(?:diamonds)|(?:diet)|(?:digital)|" +
                            "(?:direct)|(?:directory)|(?:discount)|(?:doctor)|(?:dog)|(?:domains)|(?:download)|(?:e" +
                            "arth)|(?:eco)|(?:education)|(?:email)|(?:energy)|(?:engineer)|(?:engineering)|(?:enter" +
                            "prises)|(?:equipment)|(?:esq)|(?:estate)|(?:events)|(?:exchange)|(?:expert)|(?:exposed" +
                            ")|(?:express)|(?:fail)|(?:faith)|(?:family)|(?:fans)|(?:farm)|(?:fashion)|(?:feedback)" +
                            "|(?:film)|(?:finance)|(?:financial)|(?:fish)|(?:fishing)|(?:fit)|(?:fitness)|(?:flight" +
                            "s)|(?:florist)|(?:flowers)|(?:football)|(?:forsale)|(?:foundation)|(?:fun)|(?:fund)|(?" +
                            ":furniture)|(?:futbol)|(?:fyi)|(?:gallery)|(?:game)|(?:games)|(?:garden)|(?:gay)|(?:gd" +
                            "n)|(?:gifts)|(?:gives)|(?:giving)|(?:glass)|(?:global)|(?:gmbh)|(?:gold)|(?:golf)|(?:g" +
                            "raphics)|(?:gratis)|(?:green)|(?:gripe)|(?:group)|(?:guide)|(?:guitars)|(?:guru)|(?:ha" +
                            "ir)|(?:hamburg)|(?:haus)|(?:health)|(?:healthcare)|(?:help)|(?:hiphop)|(?:hockey)|(?:h" +
                            "oldings)|(?:holiday)|(?:homes)|(?:horse)|(?:hospital)|(?:host)|(?:hosting)|(?:house)|(" +
                            "?:how)|(?:icu)|(?:info)|(?:ink)|(?:institute)|(?:insure)|(?:international)|(?:investme" +
                            "nts)|(?:irish)|(?:jewelry)|(?:jetzt)|(?:juegos)|(?:kaufen)|(?:kids)|(?:kitchen)|(?:kiw" +
                            "i)|(?:krd)|(?:kyoto)|(?:land)|(?:lat)|(?:law)|(?:lawyer)|(?:lease)|(?:legal)|(?:lgbt)|" +
                            "(?:life)|(?:lighting)|(?:limited)|(?:limo)|(?:link)|(?:live)|(?:loan)|(?:loans)|(?:lol" +
                            ")|(?:london)|(?:love)|(?:ltd)|(?:ltda)|(?:luxury)|(?:maison)|(?:management)|(?:market)" +
                            "|(?:marketing)|(?:markets)|(?:mba)|(?:media)|(?:melbourne)|(?:meme)|(?:memorial)|(?:me" +
                            "n)|(?:miami)|(?:mobi)|(?:moda)|(?:moe)|(?:mom)|(?:money)|(?:monster)|(?:mortgage)|(?:m" +
                            "otorcycles)|(?:mov)|(?:movie)|(?:nagoya)|(?:name)|(?:navy)|(?:network)|(?:new)|(?:news" +
                            ")|(?:ngo)|(?:ninja)|(?:now)|(?:nyc)|(?:observer)|(?:okinawa)|(?:one)|(?:ong)|(?:onl)|(" +
                            "?:online)|(?:organic)|(?:osaka)|(?:page)|(?:paris)|(?:partners)|(?:parts)|(?:party)|(?" +
                            ":pet)|(?:phd)|(?:photo)|(?:photography)|(?:photos)|(?:pics)|(?:pictures)|(?:pink)|(?:p" +
                            "izza)|(?:place)|(?:plumbing)|(?:plus)|(?:poker)|(?:porn)|(?:press)|(?:pro)|(?:producti" +
                            "ons)|(?:prof)|(?:promo)|(?:properties)|(?:property)|(?:protection)|(?:pub)|(?:quest)|(" +
                            "?:racing)|(?:recipes)|(?:red)|(?:rehab)|(?:reise)|(?:reisen)|(?:rent)|(?:rentals)|(?:r" +
                            "epair)|(?:report)|(?:republican)|(?:rest)|(?:restaurant)|(?:review)|(?:reviews)|(?:rip" +
                            ")|(?:rocks)|(?:rodeo)|(?:rsvp)|(?:run)|(?:saarland)|(?:sale)|(?:salon)|(?:sarl)|(?:sbs" +
                            ")|(?:school)|(?:schule)|(?:science)|(?:services)|(?:sex)|(?:sexy)|(?:sh)|(?:shoes)|(?:" +
                            "shop)|(?:shopping)|(?:show)|(?:singles)|(?:site)|(?:skin)|(?:soccer)|(?:social)|(?:sof" +
                            "tware)|(?:solar)|(?:solutions)|(?:soy)|(?:space)|(?:spiegel)|(?:study)|(?:style)|(?:su" +
                            "cks)|(?:supply)|(?:support)|(?:surf)|(?:surgery)|(?:systems)|(?:tax)|(?:taxi)|(?:team)" +
                            "|(?:tech)|(?:technology)|(?:tel)|(?:theater)|(?:tips)|(?:tires)|(?:today)|(?:tools)|(?" +
                            ":top)|(?:tours)|(?:town)|(?:toys)|(?:trade)|(?:training)|(?:tube)|(?:uk)|(?:university" +
                            ")|(?:uno)|(?:vacations)|(?:ventures)|(?:vet)|(?:video)|(?:villas)|(?:vin)|(?:vip)|(?:v" +
                            "ision)|(?:vlaanderen)|(?:vodka)|(?:vote)|(?:voting)|(?:voyage)|(?:wales)|(?:wang)|(?:w" +
                            "atch)|(?:webcam)|(?:website)|(?:wedding)|(?:wiki)|(?:wine)|(?:work)|(?:works)|(?:world" +
                            ")|(?:wtf)|(?:xyz)|(?:yoga)|(?:yokohama)|(?:you)|(?:zone)|(?:ac)|(?:ad)|(?:ae)|(?:af)|(" +
                            "?:ag)|(?:ai)|(?:al)|(?:am)|(?:an)|(?:ao)|(?:aq)|(?:ar)|(?:as)|(?:at)|(?:au)|(?:aw)|(?:" +
                            "ax)|(?:az)|(?:ba)|(?:bb)|(?:bd)|(?:be)|(?:bf)|(?:bg)|(?:bh)|(?:bi)|(?:bj)|(?:bm)|(?:bn" +
                            ")|(?:bo)|(?:br)|(?:bs)|(?:bt)|(?:bv)|(?:bw)|(?:by)|(?:bz)|(?:ca)|(?:cc)|(?:cd)|(?:cf)|" +
                            "(?:cg)|(?:ch)|(?:ci)|(?:ck)|(?:cl)|(?:cm)|(?:cn)|(?:co)|(?:cr)|(?:cu)|(?:cv)|(?:cw)|(?" +
                            ":cx)|(?:cy)|(?:cz)|(?:de)|(?:dj)|(?:dk)|(?:dm)|(?:do)|(?:dz)|(?:ec)|(?:ee)|(?:eg)|(?:e" +
                            "r)|(?:es)|(?:et)|(?:eu)|(?:fi)|(?:fj)|(?:fk)|(?:fm)|(?:fo)|(?:fr)|(?:ga)|(?:gb)|(?:gd)" +
                            "|(?:ge)|(?:gf)|(?:gg)|(?:gh)|(?:gi)|(?:gl)|(?:gm)|(?:gn)|(?:gp)|(?:gq)|(?:gr)|(?:gs)|(" +
                            "?:gt)|(?:gu)|(?:gw)|(?:gy)|(?:hk)|(?:hm)|(?:hn)|(?:hr)|(?:ht)|(?:hu)|(?:id)|(?:ie)|(?:" +
                            "il)|(?:im)|(?:in)|(?:io)|(?:iq)|(?:ir)|(?:is)|(?:it)|(?:je)|(?:jm)|(?:jo)|(?:jp)|(?:ke" +
                            ")|(?:kg)|(?:kh)|(?:ki)|(?:km)|(?:kn)|(?:kp)|(?:kr)|(?:kw)|(?:ky)|(?:kz)|(?:la)|(?:lb)|" +
                            "(?:lc)|(?:li)|(?:lk)|(?:lr)|(?:ls)|(?:lt)|(?:lu)|(?:lv)|(?:ly)|(?:ma)|(?:mc)|(?:md)|(?" +
                            ":me)|(?:mg)|(?:mh)|(?:mk)|(?:ml)|(?:mm)|(?:mn)|(?:mo)|(?:mp)|(?:mq)|(?:mr)|(?:ms)|(?:m" +
                            "t)|(?:mu)|(?:mv)|(?:mw)|(?:mx)|(?:my)|(?:mz)|(?:na)|(?:nc)|(?:ne)|(?:nf)|(?:ng)|(?:ni)" +
                            "|(?:nl)|(?:no)|(?:np)|(?:nr)|(?:nu)|(?:nz)|(?:om)|(?:pa)|(?:pe)|(?:pf)|(?:pg)|(?:ph)|(" +
                            "?:pk)|(?:pl)|(?:pm)|(?:pn)|(?:pr)|(?:ps)|(?:pt)|(?:pw)|(?:py)|(?:qa)|(?:re)|(?:ro)|(?:" +
                            "rs)|(?:ru)|(?:rw)|(?:sa)|(?:sb)|(?:sc)|(?:sd)|(?:se)|(?:sg)|(?:sh)|(?:si)|(?:sj)|(?:sk" +
                            ")|(?:sl)|(?:sm)|(?:sn)|(?:so)|(?:sr)|(?:st)|(?:su)|(?:sv)|(?:sx)|(?:sy)|(?:sz)|(?:tc)|" +
                            "(?:td)|(?:tf)|(?:tg)|(?:th)|(?:tj)|(?:tk)|(?:tl)|(?:tm)|(?:tn)|(?:to)|(?:tp)|(?:tr)|(?" +
                            ":tt)|(?:tv)|(?:tw)|(?:tz)|(?:ua)|(?:ug)|(?:uk)|(?:us)|(?:uy)|(?:uz)|(?:va)|(?:vc)|(?:v" +
                            "e)|(?:vg)|(?:vi)|(?:vn)|(?:vu)|(?:wf)|(?:ws)|(?:ye)|(?:yt)|(?:za)|(?:zm)|(?:zw))(?:/[^" +
                            "\\s()<>\\\"']*)?)",
                        0.6,
                    ),
                    ScoredPattern(
                        "Non schema URL",
                        """(?i)(?<![@\w.-])((www\d{0,3}[.])?[a-z0-9.\-]{1,253}[.](?:(?:com)|(?:edu)|(?:gov)|(?:int)""" +
                            """|(?:mi""" +
                            "l)|(?:net)|(?:onl)|(?:org)|(?:pro)|(?:red)|(?:tel)|(?:uno)|(?:xxx)|(?:academy)|(?:" +
                            "accountant)|(?:accountants)|(?:actor)|(?:adult)|(?:africa)|(?:agency)|(?:airforce)" +
                            "|(?:apartments)|(?:app)|(?:archi)|(?:army)|(?:art)|(?:asia)|(?:associates)|(?:atto" +
                            "rney)|(?:auction)|(?:audio)|(?:auto)|(?:autos)|(?:baby)|(?:band)|(?:bar)|(?:bargai" +
                            "ns)|(?:beer)|(?:berlin)|(?:best)|(?:bet)|(?:bid)|(?:bike)|(?:bio)|(?:black)|(?:bla" +
                            "ckfriday)|(?:blog)|(?:blue)|(?:boats)|(?:bond)|(?:boo)|(?:boston)|(?:bot)|(?:bouti" +
                            "que)|(?:build)|(?:builders)|(?:business)|(?:buzz)|(?:cab)|(?:cafe)|(?:cam)|(?:came" +
                            "ra)|(?:camp)|(?:capital)|(?:car)|(?:cards)|(?:care)|(?:careers)|(?:cars)|(?:casa)|" +
                            "(?:cash)|(?:casino)|(?:catering)|(?:center)|(?:ceo)|(?:cfd)|(?:charity)|(?:chat)|(" +
                            "?:cheap)|(?:christmas)|(?:church)|(?:city)|(?:claims)|(?:cleaning)|(?:click)|(?:cl" +
                            "inic)|(?:clothing)|(?:cloud)|(?:club)|(?:codes)|(?:coffee)|(?:college)|(?:com)|(?:" +
                            "community)|(?:company)|(?:computer)|(?:condos)|(?:construction)|(?:consulting)|(?:" +
                            "contact)|(?:contractors)|(?:cooking)|(?:cool)|(?:coupons)|(?:courses)|(?:credit)|(" +
                            "?:creditcard)|(?:cricket)|(?:cruises)|(?:cyou)|(?:dad)|(?:dance)|(?:date)|(?:datin" +
                            "g)|(?:day)|(?:degree)|(?:delivery)|(?:democrat)|(?:dental)|(?:dentist)|(?:desi)|(?" +
                            ":design)|(?:dev)|(?:diamonds)|(?:diet)|(?:digital)|(?:direct)|(?:directory)|(?:dis" +
                            "count)|(?:doctor)|(?:dog)|(?:domains)|(?:download)|(?:earth)|(?:eco)|(?:education)" +
                            "|(?:email)|(?:energy)|(?:engineer)|(?:engineering)|(?:enterprises)|(?:equipment)|(" +
                            "?:esq)|(?:estate)|(?:events)|(?:exchange)|(?:expert)|(?:exposed)|(?:express)|(?:fa" +
                            "il)|(?:faith)|(?:family)|(?:fans)|(?:farm)|(?:fashion)|(?:feedback)|(?:film)|(?:fi" +
                            "nance)|(?:financial)|(?:fish)|(?:fishing)|(?:fit)|(?:fitness)|(?:flights)|(?:flori" +
                            "st)|(?:flowers)|(?:football)|(?:forsale)|(?:foundation)|(?:fun)|(?:fund)|(?:furnit" +
                            "ure)|(?:futbol)|(?:fyi)|(?:gallery)|(?:game)|(?:games)|(?:garden)|(?:gay)|(?:gdn)|" +
                            "(?:gifts)|(?:gives)|(?:giving)|(?:glass)|(?:global)|(?:gmbh)|(?:gold)|(?:golf)|(?:" +
                            "graphics)|(?:gratis)|(?:green)|(?:gripe)|(?:group)|(?:guide)|(?:guitars)|(?:guru)|" +
                            "(?:hair)|(?:hamburg)|(?:haus)|(?:health)|(?:healthcare)|(?:help)|(?:hiphop)|(?:hoc" +
                            "key)|(?:holdings)|(?:holiday)|(?:homes)|(?:horse)|(?:hospital)|(?:host)|(?:hosting" +
                            ")|(?:house)|(?:how)|(?:icu)|(?:info)|(?:ink)|(?:institute)|(?:insure)|(?:internati" +
                            "onal)|(?:investments)|(?:irish)|(?:jewelry)|(?:jetzt)|(?:juegos)|(?:kaufen)|(?:kid" +
                            "s)|(?:kitchen)|(?:kiwi)|(?:krd)|(?:kyoto)|(?:land)|(?:lat)|(?:law)|(?:lawyer)|(?:l" +
                            "ease)|(?:legal)|(?:lgbt)|(?:life)|(?:lighting)|(?:limited)|(?:limo)|(?:link)|(?:li" +
                            "ve)|(?:loan)|(?:loans)|(?:lol)|(?:london)|(?:love)|(?:ltd)|(?:ltda)|(?:luxury)|(?:" +
                            "maison)|(?:management)|(?:market)|(?:marketing)|(?:markets)|(?:mba)|(?:media)|(?:m" +
                            "elbourne)|(?:meme)|(?:memorial)|(?:men)|(?:miami)|(?:mobi)|(?:moda)|(?:moe)|(?:mom" +
                            ")|(?:money)|(?:monster)|(?:mortgage)|(?:motorcycles)|(?:mov)|(?:movie)|(?:nagoya)|" +
                            "(?:name)|(?:navy)|(?:network)|(?:new)|(?:news)|(?:ngo)|(?:ninja)|(?:now)|(?:nyc)|(" +
                            "?:observer)|(?:okinawa)|(?:one)|(?:ong)|(?:onl)|(?:online)|(?:organic)|(?:osaka)|(" +
                            "?:page)|(?:paris)|(?:partners)|(?:parts)|(?:party)|(?:pet)|(?:phd)|(?:photo)|(?:ph" +
                            "otography)|(?:photos)|(?:pics)|(?:pictures)|(?:pink)|(?:pizza)|(?:place)|(?:plumbi" +
                            "ng)|(?:plus)|(?:poker)|(?:porn)|(?:press)|(?:pro)|(?:productions)|(?:prof)|(?:prom" +
                            "o)|(?:properties)|(?:property)|(?:protection)|(?:pub)|(?:quest)|(?:racing)|(?:reci" +
                            "pes)|(?:red)|(?:rehab)|(?:reise)|(?:reisen)|(?:rent)|(?:rentals)|(?:repair)|(?:rep" +
                            "ort)|(?:republican)|(?:rest)|(?:restaurant)|(?:review)|(?:reviews)|(?:rip)|(?:rock" +
                            "s)|(?:rodeo)|(?:rsvp)|(?:run)|(?:saarland)|(?:sale)|(?:salon)|(?:sarl)|(?:sbs)|(?:" +
                            "school)|(?:schule)|(?:science)|(?:services)|(?:sex)|(?:sexy)|(?:sh)|(?:shoes)|(?:s" +
                            "hop)|(?:shopping)|(?:show)|(?:singles)|(?:site)|(?:skin)|(?:soccer)|(?:social)|(?:" +
                            "software)|(?:solar)|(?:solutions)|(?:soy)|(?:space)|(?:spiegel)|(?:study)|(?:style" +
                            ")|(?:sucks)|(?:supply)|(?:support)|(?:surf)|(?:surgery)|(?:systems)|(?:tax)|(?:tax" +
                            "i)|(?:team)|(?:tech)|(?:technology)|(?:tel)|(?:theater)|(?:tips)|(?:tires)|(?:toda" +
                            "y)|(?:tools)|(?:top)|(?:tours)|(?:town)|(?:toys)|(?:trade)|(?:training)|(?:tube)|(" +
                            "?:uk)|(?:university)|(?:uno)|(?:vacations)|(?:ventures)|(?:vet)|(?:video)|(?:villa" +
                            "s)|(?:vin)|(?:vip)|(?:vision)|(?:vlaanderen)|(?:vodka)|(?:vote)|(?:voting)|(?:voya" +
                            "ge)|(?:wales)|(?:wang)|(?:watch)|(?:webcam)|(?:website)|(?:wedding)|(?:wiki)|(?:wi" +
                            "ne)|(?:work)|(?:works)|(?:world)|(?:wtf)|(?:xyz)|(?:yoga)|(?:yokohama)|(?:you)|(?:" +
                            "zone)|(?:ac)|(?:ad)|(?:ae)|(?:af)|(?:ag)|(?:ai)|(?:al)|(?:am)|(?:an)|(?:ao)|(?:aq)" +
                            "|(?:ar)|(?:as)|(?:at)|(?:au)|(?:aw)|(?:ax)|(?:az)|(?:ba)|(?:bb)|(?:bd)|(?:be)|(?:b" +
                            "f)|(?:bg)|(?:bh)|(?:bi)|(?:bj)|(?:bm)|(?:bn)|(?:bo)|(?:br)|(?:bs)|(?:bt)|(?:bv)|(?" +
                            ":bw)|(?:by)|(?:bz)|(?:ca)|(?:cc)|(?:cd)|(?:cf)|(?:cg)|(?:ch)|(?:ci)|(?:ck)|(?:cl)|" +
                            "(?:cm)|(?:cn)|(?:co)|(?:cr)|(?:cu)|(?:cv)|(?:cw)|(?:cx)|(?:cy)|(?:cz)|(?:de)|(?:dj" +
                            ")|(?:dk)|(?:dm)|(?:do)|(?:dz)|(?:ec)|(?:ee)|(?:eg)|(?:er)|(?:es)|(?:et)|(?:eu)|(?:" +
                            "fi)|(?:fj)|(?:fk)|(?:fm)|(?:fo)|(?:fr)|(?:ga)|(?:gb)|(?:gd)|(?:ge)|(?:gf)|(?:gg)|(" +
                            "?:gh)|(?:gi)|(?:gl)|(?:gm)|(?:gn)|(?:gp)|(?:gq)|(?:gr)|(?:gs)|(?:gt)|(?:gu)|(?:gw)" +
                            "|(?:gy)|(?:hk)|(?:hm)|(?:hn)|(?:hr)|(?:ht)|(?:hu)|(?:id)|(?:ie)|(?:il)|(?:im)|(?:i" +
                            "n)|(?:io)|(?:iq)|(?:ir)|(?:is)|(?:it)|(?:je)|(?:jm)|(?:jo)|(?:jp)|(?:ke)|(?:kg)|(?" +
                            ":kh)|(?:ki)|(?:km)|(?:kn)|(?:kp)|(?:kr)|(?:kw)|(?:ky)|(?:kz)|(?:la)|(?:lb)|(?:lc)|" +
                            "(?:li)|(?:lk)|(?:lr)|(?:ls)|(?:lt)|(?:lu)|(?:lv)|(?:ly)|(?:ma)|(?:mc)|(?:md)|(?:me" +
                            ")|(?:mg)|(?:mh)|(?:mk)|(?:ml)|(?:mm)|(?:mn)|(?:mo)|(?:mp)|(?:mq)|(?:mr)|(?:ms)|(?:" +
                            "mt)|(?:mu)|(?:mv)|(?:mw)|(?:mx)|(?:my)|(?:mz)|(?:na)|(?:nc)|(?:ne)|(?:nf)|(?:ng)|(" +
                            "?:ni)|(?:nl)|(?:no)|(?:np)|(?:nr)|(?:nu)|(?:nz)|(?:om)|(?:pa)|(?:pe)|(?:pf)|(?:pg)" +
                            "|(?:ph)|(?:pk)|(?:pl)|(?:pm)|(?:pn)|(?:pr)|(?:ps)|(?:pt)|(?:pw)|(?:py)|(?:qa)|(?:r" +
                            "e)|(?:ro)|(?:rs)|(?:ru)|(?:rw)|(?:sa)|(?:sb)|(?:sc)|(?:sd)|(?:se)|(?:sg)|(?:sh)|(?" +
                            ":si)|(?:sj)|(?:sk)|(?:sl)|(?:sm)|(?:sn)|(?:so)|(?:sr)|(?:st)|(?:su)|(?:sv)|(?:sx)|" +
                            "(?:sy)|(?:sz)|(?:tc)|(?:td)|(?:tf)|(?:tg)|(?:th)|(?:tj)|(?:tk)|(?:tl)|(?:tm)|(?:tn" +
                            ")|(?:to)|(?:tp)|(?:tr)|(?:tt)|(?:tv)|(?:tw)|(?:tz)|(?:ua)|(?:ug)|(?:uk)|(?:us)|(?:" +
                            "uy)|(?:uz)|(?:va)|(?:vc)|(?:ve)|(?:vg)|(?:vi)|(?:vn)|(?:vu)|(?:wf)|(?:ws)|(?:ye)|(" +
                            "?:yt)|(?:za)|(?:zm)|(?:zw))(?![a-z0-9@_-])(?:/[^\\s()<>\\\"']*)?)",
                        0.5,
                    ),
                    ScoredPattern(
                        "Quoted URL",
                        "(?i)[\"'](https?://((www\\d{0,3}[.])?[a-z0-9.\\-]{1,253}[.](?:(?:com)|(?:edu)|(?:gov)|(?:" +
                            "int)|(?:mil)|(?:net)|(?:onl)|(?:org)|(?:pro)|(?:red)|(?:tel)|(?:uno)|(?:xxx)|(?:academ" +
                            "y)|(?:accountant)|(?:accountants)|(?:actor)|(?:adult)|(?:africa)|(?:agency)|(?:airforc" +
                            "e)|(?:apartments)|(?:app)|(?:archi)|(?:army)|(?:art)|(?:asia)|(?:associates)|(?:attorn" +
                            "ey)|(?:auction)|(?:audio)|(?:auto)|(?:autos)|(?:baby)|(?:band)|(?:bar)|(?:bargains)|(?" +
                            ":beer)|(?:berlin)|(?:best)|(?:bet)|(?:bid)|(?:bike)|(?:bio)|(?:black)|(?:blackfriday)|" +
                            "(?:blog)|(?:blue)|(?:boats)|(?:bond)|(?:boo)|(?:boston)|(?:bot)|(?:boutique)|(?:build)" +
                            "|(?:builders)|(?:business)|(?:buzz)|(?:cab)|(?:cafe)|(?:cam)|(?:camera)|(?:camp)|(?:ca" +
                            "pital)|(?:car)|(?:cards)|(?:care)|(?:careers)|(?:cars)|(?:casa)|(?:cash)|(?:casino)|(?" +
                            ":catering)|(?:center)|(?:ceo)|(?:cfd)|(?:charity)|(?:chat)|(?:cheap)|(?:christmas)|(?:" +
                            "church)|(?:city)|(?:claims)|(?:cleaning)|(?:click)|(?:clinic)|(?:clothing)|(?:cloud)|(" +
                            "?:club)|(?:codes)|(?:coffee)|(?:college)|(?:com)|(?:community)|(?:company)|(?:computer" +
                            ")|(?:condos)|(?:construction)|(?:consulting)|(?:contact)|(?:contractors)|(?:cooking)|(" +
                            "?:cool)|(?:coupons)|(?:courses)|(?:credit)|(?:creditcard)|(?:cricket)|(?:cruises)|(?:c" +
                            "you)|(?:dad)|(?:dance)|(?:date)|(?:dating)|(?:day)|(?:degree)|(?:delivery)|(?:democrat" +
                            ")|(?:dental)|(?:dentist)|(?:desi)|(?:design)|(?:dev)|(?:diamonds)|(?:diet)|(?:digital)" +
                            "|(?:direct)|(?:directory)|(?:discount)|(?:doctor)|(?:dog)|(?:domains)|(?:download)|(?:" +
                            "earth)|(?:eco)|(?:education)|(?:email)|(?:energy)|(?:engineer)|(?:engineering)|(?:ente" +
                            "rprises)|(?:equipment)|(?:esq)|(?:estate)|(?:events)|(?:exchange)|(?:expert)|(?:expose" +
                            "d)|(?:express)|(?:fail)|(?:faith)|(?:family)|(?:fans)|(?:farm)|(?:fashion)|(?:feedback" +
                            ")|(?:film)|(?:finance)|(?:financial)|(?:fish)|(?:fishing)|(?:fit)|(?:fitness)|(?:fligh" +
                            "ts)|(?:florist)|(?:flowers)|(?:football)|(?:forsale)|(?:foundation)|(?:fun)|(?:fund)|(" +
                            "?:furniture)|(?:futbol)|(?:fyi)|(?:gallery)|(?:game)|(?:games)|(?:garden)|(?:gay)|(?:g" +
                            "dn)|(?:gifts)|(?:gives)|(?:giving)|(?:glass)|(?:global)|(?:gmbh)|(?:gold)|(?:golf)|(?:" +
                            "graphics)|(?:gratis)|(?:green)|(?:gripe)|(?:group)|(?:guide)|(?:guitars)|(?:guru)|(?:h" +
                            "air)|(?:hamburg)|(?:haus)|(?:health)|(?:healthcare)|(?:help)|(?:hiphop)|(?:hockey)|(?:" +
                            "holdings)|(?:holiday)|(?:homes)|(?:horse)|(?:hospital)|(?:host)|(?:hosting)|(?:house)|" +
                            "(?:how)|(?:icu)|(?:info)|(?:ink)|(?:institute)|(?:insure)|(?:international)|(?:investm" +
                            "ents)|(?:irish)|(?:jewelry)|(?:jetzt)|(?:juegos)|(?:kaufen)|(?:kids)|(?:kitchen)|(?:ki" +
                            "wi)|(?:krd)|(?:kyoto)|(?:land)|(?:lat)|(?:law)|(?:lawyer)|(?:lease)|(?:legal)|(?:lgbt)" +
                            "|(?:life)|(?:lighting)|(?:limited)|(?:limo)|(?:link)|(?:live)|(?:loan)|(?:loans)|(?:lo" +
                            "l)|(?:london)|(?:love)|(?:ltd)|(?:ltda)|(?:luxury)|(?:maison)|(?:management)|(?:market" +
                            ")|(?:marketing)|(?:markets)|(?:mba)|(?:media)|(?:melbourne)|(?:meme)|(?:memorial)|(?:m" +
                            "en)|(?:miami)|(?:mobi)|(?:moda)|(?:moe)|(?:mom)|(?:money)|(?:monster)|(?:mortgage)|(?:" +
                            "motorcycles)|(?:mov)|(?:movie)|(?:nagoya)|(?:name)|(?:navy)|(?:network)|(?:new)|(?:new" +
                            "s)|(?:ngo)|(?:ninja)|(?:now)|(?:nyc)|(?:observer)|(?:okinawa)|(?:one)|(?:ong)|(?:onl)|" +
                            "(?:online)|(?:organic)|(?:osaka)|(?:page)|(?:paris)|(?:partners)|(?:parts)|(?:party)|(" +
                            "?:pet)|(?:phd)|(?:photo)|(?:photography)|(?:photos)|(?:pics)|(?:pictures)|(?:pink)|(?:" +
                            "pizza)|(?:place)|(?:plumbing)|(?:plus)|(?:poker)|(?:porn)|(?:press)|(?:pro)|(?:product" +
                            "ions)|(?:prof)|(?:promo)|(?:properties)|(?:property)|(?:protection)|(?:pub)|(?:quest)|" +
                            "(?:racing)|(?:recipes)|(?:red)|(?:rehab)|(?:reise)|(?:reisen)|(?:rent)|(?:rentals)|(?:" +
                            "repair)|(?:report)|(?:republican)|(?:rest)|(?:restaurant)|(?:review)|(?:reviews)|(?:ri" +
                            "p)|(?:rocks)|(?:rodeo)|(?:rsvp)|(?:run)|(?:saarland)|(?:sale)|(?:salon)|(?:sarl)|(?:sb" +
                            "s)|(?:school)|(?:schule)|(?:science)|(?:services)|(?:sex)|(?:sexy)|(?:sh)|(?:shoes)|(?" +
                            ":shop)|(?:shopping)|(?:show)|(?:singles)|(?:site)|(?:skin)|(?:soccer)|(?:social)|(?:so" +
                            "ftware)|(?:solar)|(?:solutions)|(?:soy)|(?:space)|(?:spiegel)|(?:study)|(?:style)|(?:s" +
                            "ucks)|(?:supply)|(?:support)|(?:surf)|(?:surgery)|(?:systems)|(?:tax)|(?:taxi)|(?:team" +
                            ")|(?:tech)|(?:technology)|(?:tel)|(?:theater)|(?:tips)|(?:tires)|(?:today)|(?:tools)|(" +
                            "?:top)|(?:tours)|(?:town)|(?:toys)|(?:trade)|(?:training)|(?:tube)|(?:uk)|(?:universit" +
                            "y)|(?:uno)|(?:vacations)|(?:ventures)|(?:vet)|(?:video)|(?:villas)|(?:vin)|(?:vip)|(?:" +
                            "vision)|(?:vlaanderen)|(?:vodka)|(?:vote)|(?:voting)|(?:voyage)|(?:wales)|(?:wang)|(?:" +
                            "watch)|(?:webcam)|(?:website)|(?:wedding)|(?:wiki)|(?:wine)|(?:work)|(?:works)|(?:worl" +
                            "d)|(?:wtf)|(?:xyz)|(?:yoga)|(?:yokohama)|(?:you)|(?:zone)|(?:ac)|(?:ad)|(?:ae)|(?:af)|" +
                            "(?:ag)|(?:ai)|(?:al)|(?:am)|(?:an)|(?:ao)|(?:aq)|(?:ar)|(?:as)|(?:at)|(?:au)|(?:aw)|(?" +
                            ":ax)|(?:az)|(?:ba)|(?:bb)|(?:bd)|(?:be)|(?:bf)|(?:bg)|(?:bh)|(?:bi)|(?:bj)|(?:bm)|(?:b" +
                            "n)|(?:bo)|(?:br)|(?:bs)|(?:bt)|(?:bv)|(?:bw)|(?:by)|(?:bz)|(?:ca)|(?:cc)|(?:cd)|(?:cf)" +
                            "|(?:cg)|(?:ch)|(?:ci)|(?:ck)|(?:cl)|(?:cm)|(?:cn)|(?:co)|(?:cr)|(?:cu)|(?:cv)|(?:cw)|(" +
                            "?:cx)|(?:cy)|(?:cz)|(?:de)|(?:dj)|(?:dk)|(?:dm)|(?:do)|(?:dz)|(?:ec)|(?:ee)|(?:eg)|(?:" +
                            "er)|(?:es)|(?:et)|(?:eu)|(?:fi)|(?:fj)|(?:fk)|(?:fm)|(?:fo)|(?:fr)|(?:ga)|(?:gb)|(?:gd" +
                            ")|(?:ge)|(?:gf)|(?:gg)|(?:gh)|(?:gi)|(?:gl)|(?:gm)|(?:gn)|(?:gp)|(?:gq)|(?:gr)|(?:gs)|" +
                            "(?:gt)|(?:gu)|(?:gw)|(?:gy)|(?:hk)|(?:hm)|(?:hn)|(?:hr)|(?:ht)|(?:hu)|(?:id)|(?:ie)|(?" +
                            ":il)|(?:im)|(?:in)|(?:io)|(?:iq)|(?:ir)|(?:is)|(?:it)|(?:je)|(?:jm)|(?:jo)|(?:jp)|(?:k" +
                            "e)|(?:kg)|(?:kh)|(?:ki)|(?:km)|(?:kn)|(?:kp)|(?:kr)|(?:kw)|(?:ky)|(?:kz)|(?:la)|(?:lb)" +
                            "|(?:lc)|(?:li)|(?:lk)|(?:lr)|(?:ls)|(?:lt)|(?:lu)|(?:lv)|(?:ly)|(?:ma)|(?:mc)|(?:md)|(" +
                            "?:me)|(?:mg)|(?:mh)|(?:mk)|(?:ml)|(?:mm)|(?:mn)|(?:mo)|(?:mp)|(?:mq)|(?:mr)|(?:ms)|(?:" +
                            "mt)|(?:mu)|(?:mv)|(?:mw)|(?:mx)|(?:my)|(?:mz)|(?:na)|(?:nc)|(?:ne)|(?:nf)|(?:ng)|(?:ni" +
                            ")|(?:nl)|(?:no)|(?:np)|(?:nr)|(?:nu)|(?:nz)|(?:om)|(?:pa)|(?:pe)|(?:pf)|(?:pg)|(?:ph)|" +
                            "(?:pk)|(?:pl)|(?:pm)|(?:pn)|(?:pr)|(?:ps)|(?:pt)|(?:pw)|(?:py)|(?:qa)|(?:re)|(?:ro)|(?" +
                            ":rs)|(?:ru)|(?:rw)|(?:sa)|(?:sb)|(?:sc)|(?:sd)|(?:se)|(?:sg)|(?:sh)|(?:si)|(?:sj)|(?:s" +
                            "k)|(?:sl)|(?:sm)|(?:sn)|(?:so)|(?:sr)|(?:st)|(?:su)|(?:sv)|(?:sx)|(?:sy)|(?:sz)|(?:tc)" +
                            "|(?:td)|(?:tf)|(?:tg)|(?:th)|(?:tj)|(?:tk)|(?:tl)|(?:tm)|(?:tn)|(?:to)|(?:tp)|(?:tr)|(" +
                            "?:tt)|(?:tv)|(?:tw)|(?:tz)|(?:ua)|(?:ug)|(?:uk)|(?:us)|(?:uy)|(?:uz)|(?:va)|(?:vc)|(?:" +
                            "ve)|(?:vg)|(?:vi)|(?:vn)|(?:vu)|(?:wf)|(?:ws)|(?:ye)|(?:yt)|(?:za)|(?:zm)|(?:zw))(?:/[" +
                            "^\\s()<>\\\"']*)?))[\"']",
                        0.6,
                    ),
                    ScoredPattern(
                        "Quoted Non-schema URL",
                        "(?i)[\"'](((www\\d{0,3}[.])?[a-z0-9.\\-]{1,253}[.](?:(?:com)|(?:edu)|(?:gov)|(?:int)|(?:m" +
                            "il)|(?:net)|(?:onl)|(?:org)|(?:pro)|(?:red)|(?:tel)|(?:uno)|(?:xxx)|(?:academy)|(?:acc" +
                            "ountant)|(?:accountants)|(?:actor)|(?:adult)|(?:africa)|(?:agency)|(?:airforce)|(?:apa" +
                            "rtments)|(?:app)|(?:archi)|(?:army)|(?:art)|(?:asia)|(?:associates)|(?:attorney)|(?:au" +
                            "ction)|(?:audio)|(?:auto)|(?:autos)|(?:baby)|(?:band)|(?:bar)|(?:bargains)|(?:beer)|(?" +
                            ":berlin)|(?:best)|(?:bet)|(?:bid)|(?:bike)|(?:bio)|(?:black)|(?:blackfriday)|(?:blog)|" +
                            "(?:blue)|(?:boats)|(?:bond)|(?:boo)|(?:boston)|(?:bot)|(?:boutique)|(?:build)|(?:build" +
                            "ers)|(?:business)|(?:buzz)|(?:cab)|(?:cafe)|(?:cam)|(?:camera)|(?:camp)|(?:capital)|(?" +
                            ":car)|(?:cards)|(?:care)|(?:careers)|(?:cars)|(?:casa)|(?:cash)|(?:casino)|(?:catering" +
                            ")|(?:center)|(?:ceo)|(?:cfd)|(?:charity)|(?:chat)|(?:cheap)|(?:christmas)|(?:church)|(" +
                            "?:city)|(?:claims)|(?:cleaning)|(?:click)|(?:clinic)|(?:clothing)|(?:cloud)|(?:club)|(" +
                            "?:codes)|(?:coffee)|(?:college)|(?:com)|(?:community)|(?:company)|(?:computer)|(?:cond" +
                            "os)|(?:construction)|(?:consulting)|(?:contact)|(?:contractors)|(?:cooking)|(?:cool)|(" +
                            "?:coupons)|(?:courses)|(?:credit)|(?:creditcard)|(?:cricket)|(?:cruises)|(?:cyou)|(?:d" +
                            "ad)|(?:dance)|(?:date)|(?:dating)|(?:day)|(?:degree)|(?:delivery)|(?:democrat)|(?:dent" +
                            "al)|(?:dentist)|(?:desi)|(?:design)|(?:dev)|(?:diamonds)|(?:diet)|(?:digital)|(?:direc" +
                            "t)|(?:directory)|(?:discount)|(?:doctor)|(?:dog)|(?:domains)|(?:download)|(?:earth)|(?" +
                            ":eco)|(?:education)|(?:email)|(?:energy)|(?:engineer)|(?:engineering)|(?:enterprises)|" +
                            "(?:equipment)|(?:esq)|(?:estate)|(?:events)|(?:exchange)|(?:expert)|(?:exposed)|(?:exp" +
                            "ress)|(?:fail)|(?:faith)|(?:family)|(?:fans)|(?:farm)|(?:fashion)|(?:feedback)|(?:film" +
                            ")|(?:finance)|(?:financial)|(?:fish)|(?:fishing)|(?:fit)|(?:fitness)|(?:flights)|(?:fl" +
                            "orist)|(?:flowers)|(?:football)|(?:forsale)|(?:foundation)|(?:fun)|(?:fund)|(?:furnitu" +
                            "re)|(?:futbol)|(?:fyi)|(?:gallery)|(?:game)|(?:games)|(?:garden)|(?:gay)|(?:gdn)|(?:gi" +
                            "fts)|(?:gives)|(?:giving)|(?:glass)|(?:global)|(?:gmbh)|(?:gold)|(?:golf)|(?:graphics)" +
                            "|(?:gratis)|(?:green)|(?:gripe)|(?:group)|(?:guide)|(?:guitars)|(?:guru)|(?:hair)|(?:h" +
                            "amburg)|(?:haus)|(?:health)|(?:healthcare)|(?:help)|(?:hiphop)|(?:hockey)|(?:holdings)" +
                            "|(?:holiday)|(?:homes)|(?:horse)|(?:hospital)|(?:host)|(?:hosting)|(?:house)|(?:how)|(" +
                            "?:icu)|(?:info)|(?:ink)|(?:institute)|(?:insure)|(?:international)|(?:investments)|(?:" +
                            "irish)|(?:jewelry)|(?:jetzt)|(?:juegos)|(?:kaufen)|(?:kids)|(?:kitchen)|(?:kiwi)|(?:kr" +
                            "d)|(?:kyoto)|(?:land)|(?:lat)|(?:law)|(?:lawyer)|(?:lease)|(?:legal)|(?:lgbt)|(?:life)" +
                            "|(?:lighting)|(?:limited)|(?:limo)|(?:link)|(?:live)|(?:loan)|(?:loans)|(?:lol)|(?:lon" +
                            "don)|(?:love)|(?:ltd)|(?:ltda)|(?:luxury)|(?:maison)|(?:management)|(?:market)|(?:mark" +
                            "eting)|(?:markets)|(?:mba)|(?:media)|(?:melbourne)|(?:meme)|(?:memorial)|(?:men)|(?:mi" +
                            "ami)|(?:mobi)|(?:moda)|(?:moe)|(?:mom)|(?:money)|(?:monster)|(?:mortgage)|(?:motorcycl" +
                            "es)|(?:mov)|(?:movie)|(?:nagoya)|(?:name)|(?:navy)|(?:network)|(?:new)|(?:news)|(?:ngo" +
                            ")|(?:ninja)|(?:now)|(?:nyc)|(?:observer)|(?:okinawa)|(?:one)|(?:ong)|(?:onl)|(?:online" +
                            ")|(?:organic)|(?:osaka)|(?:page)|(?:paris)|(?:partners)|(?:parts)|(?:party)|(?:pet)|(?" +
                            ":phd)|(?:photo)|(?:photography)|(?:photos)|(?:pics)|(?:pictures)|(?:pink)|(?:pizza)|(?" +
                            ":place)|(?:plumbing)|(?:plus)|(?:poker)|(?:porn)|(?:press)|(?:pro)|(?:productions)|(?:" +
                            "prof)|(?:promo)|(?:properties)|(?:property)|(?:protection)|(?:pub)|(?:quest)|(?:racing" +
                            ")|(?:recipes)|(?:red)|(?:rehab)|(?:reise)|(?:reisen)|(?:rent)|(?:rentals)|(?:repair)|(" +
                            "?:report)|(?:republican)|(?:rest)|(?:restaurant)|(?:review)|(?:reviews)|(?:rip)|(?:roc" +
                            "ks)|(?:rodeo)|(?:rsvp)|(?:run)|(?:saarland)|(?:sale)|(?:salon)|(?:sarl)|(?:sbs)|(?:sch" +
                            "ool)|(?:schule)|(?:science)|(?:services)|(?:sex)|(?:sexy)|(?:sh)|(?:shoes)|(?:shop)|(?" +
                            ":shopping)|(?:show)|(?:singles)|(?:site)|(?:skin)|(?:soccer)|(?:social)|(?:software)|(" +
                            "?:solar)|(?:solutions)|(?:soy)|(?:space)|(?:spiegel)|(?:study)|(?:style)|(?:sucks)|(?:" +
                            "supply)|(?:support)|(?:surf)|(?:surgery)|(?:systems)|(?:tax)|(?:taxi)|(?:team)|(?:tech" +
                            ")|(?:technology)|(?:tel)|(?:theater)|(?:tips)|(?:tires)|(?:today)|(?:tools)|(?:top)|(?" +
                            ":tours)|(?:town)|(?:toys)|(?:trade)|(?:training)|(?:tube)|(?:uk)|(?:university)|(?:uno" +
                            ")|(?:vacations)|(?:ventures)|(?:vet)|(?:video)|(?:villas)|(?:vin)|(?:vip)|(?:vision)|(" +
                            "?:vlaanderen)|(?:vodka)|(?:vote)|(?:voting)|(?:voyage)|(?:wales)|(?:wang)|(?:watch)|(?" +
                            ":webcam)|(?:website)|(?:wedding)|(?:wiki)|(?:wine)|(?:work)|(?:works)|(?:world)|(?:wtf" +
                            ")|(?:xyz)|(?:yoga)|(?:yokohama)|(?:you)|(?:zone)|(?:ac)|(?:ad)|(?:ae)|(?:af)|(?:ag)|(?" +
                            ":ai)|(?:al)|(?:am)|(?:an)|(?:ao)|(?:aq)|(?:ar)|(?:as)|(?:at)|(?:au)|(?:aw)|(?:ax)|(?:a" +
                            "z)|(?:ba)|(?:bb)|(?:bd)|(?:be)|(?:bf)|(?:bg)|(?:bh)|(?:bi)|(?:bj)|(?:bm)|(?:bn)|(?:bo)" +
                            "|(?:br)|(?:bs)|(?:bt)|(?:bv)|(?:bw)|(?:by)|(?:bz)|(?:ca)|(?:cc)|(?:cd)|(?:cf)|(?:cg)|(" +
                            "?:ch)|(?:ci)|(?:ck)|(?:cl)|(?:cm)|(?:cn)|(?:co)|(?:cr)|(?:cu)|(?:cv)|(?:cw)|(?:cx)|(?:" +
                            "cy)|(?:cz)|(?:de)|(?:dj)|(?:dk)|(?:dm)|(?:do)|(?:dz)|(?:ec)|(?:ee)|(?:eg)|(?:er)|(?:es" +
                            ")|(?:et)|(?:eu)|(?:fi)|(?:fj)|(?:fk)|(?:fm)|(?:fo)|(?:fr)|(?:ga)|(?:gb)|(?:gd)|(?:ge)|" +
                            "(?:gf)|(?:gg)|(?:gh)|(?:gi)|(?:gl)|(?:gm)|(?:gn)|(?:gp)|(?:gq)|(?:gr)|(?:gs)|(?:gt)|(?" +
                            ":gu)|(?:gw)|(?:gy)|(?:hk)|(?:hm)|(?:hn)|(?:hr)|(?:ht)|(?:hu)|(?:id)|(?:ie)|(?:il)|(?:i" +
                            "m)|(?:in)|(?:io)|(?:iq)|(?:ir)|(?:is)|(?:it)|(?:je)|(?:jm)|(?:jo)|(?:jp)|(?:ke)|(?:kg)" +
                            "|(?:kh)|(?:ki)|(?:km)|(?:kn)|(?:kp)|(?:kr)|(?:kw)|(?:ky)|(?:kz)|(?:la)|(?:lb)|(?:lc)|(" +
                            "?:li)|(?:lk)|(?:lr)|(?:ls)|(?:lt)|(?:lu)|(?:lv)|(?:ly)|(?:ma)|(?:mc)|(?:md)|(?:me)|(?:" +
                            "mg)|(?:mh)|(?:mk)|(?:ml)|(?:mm)|(?:mn)|(?:mo)|(?:mp)|(?:mq)|(?:mr)|(?:ms)|(?:mt)|(?:mu" +
                            ")|(?:mv)|(?:mw)|(?:mx)|(?:my)|(?:mz)|(?:na)|(?:nc)|(?:ne)|(?:nf)|(?:ng)|(?:ni)|(?:nl)|" +
                            "(?:no)|(?:np)|(?:nr)|(?:nu)|(?:nz)|(?:om)|(?:pa)|(?:pe)|(?:pf)|(?:pg)|(?:ph)|(?:pk)|(?" +
                            ":pl)|(?:pm)|(?:pn)|(?:pr)|(?:ps)|(?:pt)|(?:pw)|(?:py)|(?:qa)|(?:re)|(?:ro)|(?:rs)|(?:r" +
                            "u)|(?:rw)|(?:sa)|(?:sb)|(?:sc)|(?:sd)|(?:se)|(?:sg)|(?:sh)|(?:si)|(?:sj)|(?:sk)|(?:sl)" +
                            "|(?:sm)|(?:sn)|(?:so)|(?:sr)|(?:st)|(?:su)|(?:sv)|(?:sx)|(?:sy)|(?:sz)|(?:tc)|(?:td)|(" +
                            "?:tf)|(?:tg)|(?:th)|(?:tj)|(?:tk)|(?:tl)|(?:tm)|(?:tn)|(?:to)|(?:tp)|(?:tr)|(?:tt)|(?:" +
                            "tv)|(?:tw)|(?:tz)|(?:ua)|(?:ug)|(?:uk)|(?:us)|(?:uy)|(?:uz)|(?:va)|(?:vc)|(?:ve)|(?:vg" +
                            """)|(?:vi)|(?:vn)|(?:vu)|(?:wf)|(?:ws)|(?:ye)|(?:yt)|(?:za)|(?:zm)|(?:zw))(?:/[^\s()<>""" +
                            "\\\"']*)?))[\"']",
                        0.5,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "URL field name",
                """urls?\b""", """uris?\b""", """links?\b""", "website", "web.?address",
            ),
        ),
    ),

    // Issued in the United States
    ABA_ROUTING_NUMBER(
        id = 16,
        displayName = "ABA Routing Number",
        description = "A US ABA bank routing number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("aba", "routing", "abarouting", "association", "bankrouting"),
        recognizers = listOf(
            Recognizer(
                name = "AbaRoutingRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("ABA routing number (weak)", """\b[0123678]\d{8}\b""", 0.15),
                    ScoredPattern("ABA routing number", """\b[0123678]\d{3}-\d{4}-\d\b""", 0.3),
                ),
                validator = Validator.ABA_CHECKSUM,
            ),
        ),
    ),

    US_BANK_NUMBER(
        id = 17,
        displayName = "US Bank Account Number",
        description = "A US bank account number, 8 to 17 digits.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("check", "account", "account#", "acct", "bank", "save", "debit"),
        recognizers = listOf(
            Recognizer(
                name = "UsBankRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Bank Account (weak)", """\b[0-9]{8,17}\b""", 0.05),
                    ScoredPattern(
                        "Bank Account after its name",
                        """\b(?:checking|savings|bank|deposit(?:or)?)\s+account\s*(?:number|no\.?|#)?\s*""" +
                            """(?:[:#-]|is)?\s*(?<value>[0-9]{6,17})\b""",
                        0.75,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "US Bank Account Number field name",
                """bank(?:ing)?.?account(?:.?(?:number|no|num|id))?$""",
            ),
        ),
    ),

    US_DRIVER_LICENSE(
        id = 18,
        displayName = "US Driver License",
        description = "A US driver license number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("driver", "license", "permit", "lic", "identification", "dls", "cdls", "lic#", "driving"),
        recognizers = listOf(
            Recognizer(
                name = "UsLicenseRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Driver License - Alphanumeric (weak)",
                        """\b([A-Z][0-9]{3,6}|[A-Z][0-9]{5,9}|[A-Z][0-9]{6,8}|[A-Z][0-9]{4,8}|[A-Z][0-9]{9,11}|[A""" +
                            "-Z]{1,2}[0-9]{5,6}|H[0-9]{8}|V[0-9]{6}|X[0-9]{8}|A-Z]{2}[0-9]{2,5}|[A-Z]{2}[0-9]{3,7}|" +
                            "[0-9]{2}[A-Z]{3}[0-9]{5,6}|[A-Z][0-9]{13,14}|[A-Z][0-9]{18}|[A-Z][0-9]{6}R|[A-Z][0-9]{" +
                            "9}|[A-Z][0-9]{1,12}|[0-9]{9}[A-Z]|[A-Z]{2}[0-9]{6}[A-Z]|[0-9]{8}[A-Z]{2}|[0-9]{3}[A-Z]" +
                            """{2}[0-9]{4}|[A-Z][0-9][A-Z][0-9][A-Z]|[0-9]{7,8}[A-Z])\b""",
                        0.3,
                    ),
                    ScoredPattern("Driver License - Digits (very weak)", """\b([0-9]{6,14}|[0-9]{16})\b""", 0.01),
                ),
            ),
            Recognizer.forFieldName("US Driver License field name", "driver.?license", "driver.?licence"),
        ),
    ),

    US_ITIN(
        id = 19,
        displayName = "US ITIN",
        description = "US Individual Taxpayer Identification Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("individual", "taxpayer", "itin", "tax", "payer", "taxid", "tin"),
        recognizers = listOf(
            Recognizer(
                name = "UsItinRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Itin (very weak)",
                        """\b9\d{2}[- ](5\d|6[0-5]|7\d|8[0-8]|9([0-2]|[4-9]))\d{4}\b|\b9\d{2}(5\d|6[0-5]|7\d|8[0-""" +
                            """8]|9([0-2]|[4-9]))[- ]\d{4}\b""",
                        0.05,
                    ),
                    ScoredPattern("Itin (weak)", """\b9\d{2}(5\d|6[0-5]|7\d|8[0-8]|9([0-2]|[4-9]))\d{4}\b""", 0.3),
                    ScoredPattern(
                        "Itin (medium)",
                        """\b9\d{2}[- ](5\d|6[0-5]|7\d|8[0-8]|9([0-2]|[4-9]))[- ]\d{4}\b""",
                        0.5,
                    ),
                ),
            ),
        ),
    ),

    US_MBI(
        id = 20,
        displayName = "US Medicare Beneficiary ID",
        description = "A US Medicare Beneficiary Identifier.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.IDENTIFIER_FOLD,
        contextTerms = listOf("medicare", "mbi", "beneficiary", "cms", "medicaid", "hic", "hicn"),
        recognizers = listOf(
            Recognizer(
                name = "UsMbiRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "MBI (weak)",
                        """\b[0-9][ACDEFGHJKMNPQRTUVWXY][0-9ACDEFGHJKMNPQRTUVWXY][0-9][ACDEFGHJKMNPQRTUVWXY][0-9A""" +
                            """CDEFGHJKMNPQRTUVWXY][0-9][ACDEFGHJKMNPQRTUVWXY][ACDEFGHJKMNPQRTUVWXY][0-9][0-9]\b""",
                        0.3,
                    ),
                    ScoredPattern(
                        "MBI (medium)",
                        """\b[0-9][ACDEFGHJKMNPQRTUVWXY][0-9ACDEFGHJKMNPQRTUVWXY][0-9]-[ACDEFGHJKMNPQRTUVWXY][0-9""" +
                            """ACDEFGHJKMNPQRTUVWXY][0-9]-[ACDEFGHJKMNPQRTUVWXY][ACDEFGHJKMNPQRTUVWXY][0-9][0-9]\b""",
                        0.5,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "US Medicare Beneficiary ID field name",
                """\bmbi\b""", "medicare.?beneficiary", "beneficiary.?id",
            ),
        ),
    ),

    US_NPI(
        id = 21,
        displayName = "US National Provider ID",
        description = "A US National Provider Identifier.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf(
            "npi", "national provider", "provider", "npi number", "provider id", "provider identifier", "taxonomy",
        ),
        recognizers = listOf(
            Recognizer(
                name = "UsNpiRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("NPI (weak)", """\b[12]\d{9}\b""", 0.1),
                    ScoredPattern("NPI (medium)", """\b[12]\d{3}[ -]\d{3}[ -]\d{3}\b""", 0.4),
                ),
                validator = Validator.NPI_LUHN,
            ),
            Recognizer.forFieldName(
                "US National Provider ID field name",
                "npi", "national.?provider", "provider.?id", "provider.?identifier",
            ),
        ),
    ),

    US_PASSPORT(
        id = 22,
        displayName = "US Passport",
        description = "A US passport number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("passport"),
        recognizers = listOf(
            Recognizer(
                name = "UsPassportRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Passport (very weak)", """(\b[0-9]{9}\b)""", 0.05),
                    ScoredPattern("Passport Next Generation (weak)", """(\b[A-Z][0-9]{8}\b)""", 0.15),
                ),
            ),
            Recognizer.forFieldName("US Passport field name", "passport"),
        ),
    ),

    US_SSN(
        id = 23,
        displayName = "US SSN",
        description = "A US Social Security Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.DIGITS,
        contextTerms = listOf("social", "security", "ssn", "ssns", "ssid"),
        recognizers = listOf(
            Recognizer(
                name = "UsSsnRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("SSN3 (very weak)", """\b(([0-9]{3})-([0-9]{2})-([0-9]{4}))\b""", 0.05),
                    ScoredPattern("SSN4 (very weak)", """\b[0-9]{9}\b""", 0.05),
                    ScoredPattern("SSN5 (medium)", """\b([0-9]{3})[- .]([0-9]{2})[- .]([0-9]{4})\b""", 0.5),
                ),
                validator = Validator.SSN_RULES,
            ),
            Recognizer.forFieldName("US SSN field name", "ssn", "social.?security"),
        ),
    ),

    // Issued by other countries
    UK_DRIVING_LICENCE(
        id = 24,
        displayName = "UK Driving Licence",
        description = "A UK driving licence number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    UK_NHS(
        id = 25,
        displayName = "UK NHS Number",
        description = "A UK NHS number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        contextTerms = listOf("national health service", "nhs", "health services authority", "health authority"),
        recognizers = listOf(
            Recognizer(
                name = "NhsRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("NHS (medium)", """\b([0-9]{3})[- ]?([0-9]{3})[- ]?([0-9]{4})\b""", 0.5),
                ),
                validator = Validator.NHS_MOD11,
            ),
        ),
    ),

    UK_NINO(
        id = 26,
        displayName = "UK National Insurance Number",
        description = "A UK National Insurance number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    UK_PASSPORT(
        id = 27,
        displayName = "UK Passport",
        description = "A UK passport number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    UK_POSTCODE(
        id = 28,
        displayName = "UK Postcode",
        description = "A UK postcode.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    UK_VEHICLE_REGISTRATION(
        id = 29,
        displayName = "UK Vehicle Registration",
        description = "A UK vehicle registration number.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    ES_NIF(
        id = 30,
        displayName = "Spanish NIF",
        description = "A Spanish NIF personal tax ID.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    ES_NIE(
        id = 31,
        displayName = "Spanish NIE",
        description = "A Spanish foreigner identity number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    ES_PASSPORT(
        id = 32,
        displayName = "Spanish Passport",
        description = "A Spanish passport number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IT_FISCAL_CODE(
        id = 33,
        displayName = "Italian Fiscal Code",
        description = "An Italian personal identification code.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IT_DRIVER_LICENSE(
        id = 34,
        displayName = "Italian Driver License",
        description = "An Italian driver license number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IT_VAT_CODE(
        id = 35,
        displayName = "Italian VAT Code",
        description = "An Italian VAT code number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IT_PASSPORT(
        id = 36,
        displayName = "Italian Passport",
        description = "An Italian passport number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IT_IDENTITY_CARD(
        id = 37,
        displayName = "Italian Identity Card",
        description = "An Italian identity card number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    PL_PESEL(
        id = 38,
        displayName = "Polish PESEL",
        description = "A Polish PESEL number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    SG_NRIC_FIN(
        id = 39,
        displayName = "Singapore NRIC/FIN",
        description = "A Singapore National Registration Identity Card or Foreign Identification Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    SG_UEN(
        id = 40,
        displayName = "Singapore UEN",
        description = "A Singapore Unique Entity Number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    AU_ABN(
        id = 41,
        displayName = "Australian Business Number",
        description = "An Australian Business Number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    AU_ACN(
        id = 42,
        displayName = "Australian Company Number",
        description = "An Australian Company Number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    AU_TFN(
        id = 43,
        displayName = "Australian Tax File Number",
        description = "An Australian Tax File Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    AU_MEDICARE(
        id = 44,
        displayName = "Australian Medicare Number",
        description = "An Australian Medicare number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IN_PAN(
        id = 45,
        displayName = "Indian PAN",
        description = "An Indian Permanent Account Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IN_AADHAAR(
        id = 46,
        displayName = "Indian Aadhaar",
        description = "An Indian Aadhaar number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IN_VEHICLE_REGISTRATION(
        id = 47,
        displayName = "Indian Vehicle Registration",
        description = "An Indian vehicle registration number.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IN_VOTER(
        id = 48,
        displayName = "Indian Voter ID",
        description = "An Indian voter ID.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IN_PASSPORT(
        id = 49,
        displayName = "Indian Passport",
        description = "An Indian passport number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    IN_GSTIN(
        id = 50,
        displayName = "Indian GSTIN",
        description = "An Indian Goods and Services Tax Identification Number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    FI_PERSONAL_IDENTITY_CODE(
        id = 51,
        displayName = "Finnish Personal Identity Code",
        description = "A Finnish personal identity code.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    KR_DRIVER_LICENSE(
        id = 52,
        displayName = "Korean Driver License",
        description = "A Korean driver license number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    KR_FRN(
        id = 53,
        displayName = "Korean Foreigner Registration Number",
        description = "A Korean Foreigner Registration Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    KR_PASSPORT(
        id = 54,
        displayName = "Korean Passport",
        description = "A Korean passport number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    KR_BRN(
        id = 55,
        displayName = "Korean Business Registration Number",
        description = "A Korean Business Registration Number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    KR_RRN(
        id = 56,
        displayName = "Korean Resident Registration Number",
        description = "A Korean Resident Registration Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    NG_NIN(
        id = 57,
        displayName = "Nigerian National Identification Number",
        description = "A Nigerian National Identification Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    NG_VEHICLE_REGISTRATION(
        id = 58,
        displayName = "Nigerian Vehicle Registration",
        description = "A Nigerian vehicle registration plate number.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    CA_SIN(
        id = 59,
        displayName = "Canadian SIN",
        description = "A Canadian Social Insurance Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    SE_ORGANISATIONSNUMMER(
        id = 60,
        displayName = "Swedish Organisation Number",
        description = "A Swedish organisation identification number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    SE_PERSONNUMMER(
        id = 61,
        displayName = "Swedish Personal Identity Number",
        description = "A Swedish personal identity number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    TH_TNIN(
        id = 62,
        displayName = "Thai National ID Number",
        description = "A Thai National ID Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    TR_NATIONAL_ID(
        id = 63,
        displayName = "Turkish National ID",
        description = "A Turkish national identification number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    TR_LICENSE_PLATE(
        id = 64,
        displayName = "Turkish License Plate",
        description = "A Turkish vehicle license plate.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_TAX_ID(
        id = 65,
        displayName = "German Tax ID",
        description = "A German personal tax identification number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_TAX_NUMBER(
        id = 66,
        displayName = "German Tax Number",
        description = "A German tax number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_PASSPORT(
        id = 67,
        displayName = "German Passport",
        description = "A German passport number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_ID_CARD(
        id = 68,
        displayName = "German ID Card",
        description = "A German identity card number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_SOCIAL_SECURITY(
        id = 69,
        displayName = "German Social Security Number",
        description = "A German social security number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_HEALTH_INSURANCE(
        id = 70,
        displayName = "German Health Insurance Number",
        description = "A German health insurance number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_KFZ(
        id = 71,
        displayName = "German Vehicle Registration",
        description = "A German vehicle registration plate.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_HANDELSREGISTER(
        id = 72,
        displayName = "German Commercial Register Number",
        description = "A German Handelsregister number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_PLZ(
        id = 73,
        displayName = "German Postal Code",
        description = "A German postal code.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_LANR(
        id = 74,
        displayName = "German LANR",
        description = "A German lifelong physician number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_BSNR(
        id = 75,
        displayName = "German BSNR",
        description = "A German operating site number for medical practices.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_FUEHRERSCHEIN(
        id = 76,
        displayName = "German Driver License",
        description = "A German driver license number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    DE_VAT_ID(
        id = 77,
        displayName = "German VAT ID",
        description = "A German VAT identification number.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    PH_TIN(
        id = 78,
        displayName = "Philippine TIN",
        description = "A Philippine Tax Identification Number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    ZA_ID_NUMBER(
        id = 79,
        displayName = "South African ID Number",
        description = "A South African identity number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
    ),

    // Identifiers and demographic details of a person
    HEALTH_PLAN_MEMBER_ID(
        id = 80,
        displayName = "Health Plan Member ID",
        description = "A health plan beneficiary or insurance member number. Formats are payer-specific; only prefixe" +
            "d values are recognized in text.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.IDENTIFIER_FOLD,
        recognizers = listOf(
            Recognizer(
                name = "HealthPlanMemberIdRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\b(?:member|subscriber|policy|insurance|health\s+plan)\s*(?:id|no\.?|number|#)\s*[""" +
                            """-:#]?\s*(?=[A-Z0-9-]{0,17}\d)(?<value>[A-Z0-9][A-Z0-9-]{4,17})\b""",
                        0.8,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "Health Plan Member ID field name",
                "member.?id", "subscriber", "policy.?number", "insurance.?id", "payer.?id",
            ),
        ),
    ),

    DEVICE_UDI_DI(
        id = 81,
        displayName = "Device UDI-DI",
        description = "The device identifier portion of a UDI, which identifies a device model rather than a patient.",
        category = DataCategory.TECHNICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "DeviceUdiDiRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """\(01\)\d{14}""", 0.8),
                ),
            ),
            Recognizer.forFieldName("Device UDI-DI field name", "udi.?di", "device.?identifier"),
        ),
    ),

    BLOOD_TYPE(
        id = 82,
        displayName = "Blood Type",
        description = "An ABO/Rh blood type such as O+ or AB-. Only recognized in text when labelled.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "BloodTypeRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        "(?ix)\n" +
                            "                        \\bblood\\s*(?:type|group)\\s*[:=]?\\s*\n" +
                            """                        (?:A|B|AB|O)\s?(?:[+-](?!\w)|pos(?:itive)?\b|neg(?:ative)?""" +
                            """\b)""",
                        0.7,
                    ),
                ),
            ),
            Recognizer.forFieldName("Blood Type field name", "blood.?type", "blood.?group", """\babo\b"""),
        ),
    ),

    PATIENT_IDENTIFIER(
        id = 83,
        displayName = "Patient Identifier",
        description = "A patient identifier that is not known to be a medical record number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.IDENTIFIER_FOLD,
        recognizers = listOf(
            Recognizer.forFieldName("Patient Identifier field name", "patient.?id", "patient.?identifier"),
        ),
    ),

    ACCOUNT_NUMBER(
        id = 84,
        displayName = "Account Number",
        description = "An account number that is not known to be a bank account number.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.IDENTIFIER_FOLD,
        recognizers = listOf(
            Recognizer(
                name = "AccountNumberLabelRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\baccount\s*(?:number|no\.?|#|id)\s*(?:[:#-]|is)\s*(?=[A-Z-]*[0-9])""" +
                            """(?<value>[A-Z0-9][A-Z0-9-]{3,30})\b""",
                        0.75,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "Account Number field name",
                """account.?(?:number|no|num)$""", "customer.?account",
            ),
        ),
    ),

    CERTIFICATE_LICENSE_NUMBER(
        id = 85,
        displayName = "Certificate or License Number",
        description = "A certificate or license number that identifies a person.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "CertificateLicenseLabelRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\b(?:certificate|licen[cs]e)\s*(?:number|no\.?|#|id)\s*[:#-]\s*""" +
                            """(?<value>[A-Z0-9][A-Z0-9-]{3,30})\b""",
                        0.75,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "Certificate or License Number field name",
                "certificate.?number", "license.?number", "licence.?number",
            ),
        ),
    ),

    VEHICLE_IDENTIFIER(
        id = 86,
        displayName = "Vehicle Identifier",
        description = "A vehicle identification number, serial number, or license plate.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "VehicleIdentificationNumberRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """\b[A-HJ-NPR-Z0-9]{17}\b""", 0.6),
                ),
            ),
            Recognizer.forFieldName(
                "Vehicle Identifier field name",
                """\bvin\b""", "vehicle.?id", "vehicle.?identifier", "vehicle.?serial",
            ),
        ),
    ),

    DEVICE_SERIAL_NUMBER(
        id = 87,
        displayName = "Device Serial Number",
        description = "A serial number that identifies a medical device instance.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "DeviceSerialNumberLabelRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\b(?:device\s+serial\s*(?:number|no\.?|#)?|serial\s*(?:number|no\.?|#))\s*[:#-]?\s*""" +
                            """(?=[A-Z-]*[0-9])(?<value>[A-Z0-9][A-Z0-9-]{3,30})\b""",
                        0.8,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "Device Serial Number field name",
                "device.?serial", "serial.?number", "udi.?serial", "^serial\$",
            ),
        ),
    ),

    BIOMETRIC_IDENTIFIER(
        id = 88,
        displayName = "Biometric Identifier",
        description = "A fingerprint, voiceprint, retinal scan, iris scan, or comparable biometric identifier.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "BiometricTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf("fingerprint", "voiceprint", "retinal scan", "iris scan", "faceprint"),
                termScore = 0.7,
            ),
            Recognizer.forFieldName(
                "Biometric Identifier field name",
                "fingerprint", "voiceprint", "retinal.?scan", "iris.?scan", "biometric.?template",
            ),
        ),
    ),

    FULL_FACE_IMAGE(
        id = 89,
        displayName = "Full-Face Image",
        description = "A full-face photograph or comparable identifying image.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Full-Face Image field name",
                "face.?image", "facial.?photo", "patient.?photo", "profile.?photo",
            ),
        ),
    ),

    CLINICAL_TRIAL_SUBJECT_ID(
        id = 90,
        displayName = "Clinical Trial Subject ID",
        description = "An identifier assigned to a clinical trial or research participant.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "ClinicalTrialSubjectIdRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        "(?ix)\n" +
                            "                    \\b(?:(?:trial|study|research)\\s+)?(?:subject|participant)\\s*\n" +
                            """                    (?:id|no\.?|number|\#)\s*[:\#-]?\s*(?=[A-Z-]*[0-9])""" +
                            """(?<value>[A-Z0-9][A-Z0-9-]{3,30})\b""",
                        0.8,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "Clinical Trial Subject ID field name",
                "trial.?subject", "study.?subject", "research.?participant",
            ),
        ),
    ),

    AGE(
        id = 91,
        displayName = "Age",
        description = "A person's age, including ages over 89.",
        category = DataCategory.DEMOGRAPHIC,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "AgeOver89Recognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """(?i)\bage\s*[:=]?\s*(?:9\d|[1-9]\d{2,})\b""", 0.8),
                ),
            ),
            Recognizer(
                name = "AgeRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Years old", """\b\d{1,3}[- ]?(?:year|yr)s?[- ]old\b""", 0.6),
                    ScoredPattern("After the word age", """\baged?\s*[:=]?\s*\d{1,3}\b""", 0.6),
                ),
            ),
            Recognizer.forFieldName("Age field name", "^age\$", "patient.?age", "person.?age", "onset.?age"),
        ),
    ),

    RACE_ETHNICITY(
        id = 92,
        displayName = "Race or Ethnicity",
        description = "A person's reported race or ethnicity.",
        category = DataCategory.DEMOGRAPHIC,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "RaceEthnicityLabelRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """(?i)\b(?:race|ethnicity)\s*[:=]\s*[A-Z][A-Z /-]{1,50}""", 0.8),
                ),
            ),
            Recognizer.forFieldName("Race or Ethnicity field name", "race.?ethnic", "^race\$", "^ethnicity\$"),
        ),
    ),

    RELIGION(
        id = 93,
        displayName = "Religion",
        description = "A person's religion or religious affiliation.",
        category = DataCategory.DEMOGRAPHIC,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "ReligionLabelRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\b(?:religion|religious affiliation)\s*[:=]\s*[A-Z][A-Z '-]{1,50}""",
                        0.8,
                    ),
                ),
            ),
            Recognizer.forFieldName("Religion field name", "^religion\$", "religious.?affiliation", "faith.?tradition"),
        ),
    ),

    SEXUAL_ORIENTATION(
        id = 94,
        displayName = "Sexual Orientation",
        description = "A person's sexual orientation.",
        category = DataCategory.DEMOGRAPHIC,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "SexualOrientationLabelRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """(?i)\bsexual\s+orientation\s*[:=]\s*[A-Z][A-Z -]{1,40}""", 0.85),
                ),
            ),
            Recognizer.forFieldName("Sexual Orientation field name", "sexual.?orientation"),
        ),
    ),

    SEX_ASSIGNED_AT_BIRTH(
        id = 95,
        displayName = "Sex Assigned at Birth",
        description = "A person's sex assigned at birth.",
        category = DataCategory.DEMOGRAPHIC,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "SexAssignedAtBirthRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\b(?:sex assigned at birth|birth sex)\s*[:=]\s*(?:female|male|intersex|unknown|f|m""" +
                            """|x)\b""",
                        0.9,
                    ),
                ),
            ),
            Recognizer.forFieldName("Sex Assigned at Birth field name", "sex.?assigned.?at.?birth", "birth.?sex"),
        ),
    ),

    // Clinical
    MEDICAL_DISEASE_DISORDER(
        id = 96,
        displayName = "Disease/Disorder",
        description = "A disease or disorder.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Disease/Disorder field name",
                "condition", "disease", "disorder", "problem", "diagnosis", "diagnoses",
            ),
        ),
    ),

    MEDICAL_MEDICATION(
        id = 97,
        displayName = "Medication",
        description = "A medication or drug name.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Medication field name",
                "medication", "medicine", "drug", "prescription", """\brx\b""",
            ),
        ),
    ),

    MEDICAL_THERAPEUTIC_PROCEDURE(
        id = 98,
        displayName = "Therapeutic Procedure",
        description = "A treatment, surgery, or other therapeutic procedure.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Therapeutic Procedure field name",
                "procedure", "treatment", "therapy", "intervention", "operation", "surgery",
            ),
        ),
    ),

    MEDICAL_CLINICAL_EVENT(
        id = 99,
        displayName = "Clinical Event",
        description = "A clinical event.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName("Clinical Event field name", "clinical.?event", "encounter"),
        ),
    ),

    MEDICAL_BIOLOGICAL_ATTRIBUTE(
        id = 100,
        displayName = "Biological Attribute",
        description = "A biological attribute or measurement.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Biological Attribute field name",
                "vital", "blood.?pressure", """\bbp\b""", "heart.?rate", "pulse", "temperature", "respiration",
                "oxygen",
            ),
        ),
    ),

    MEDICAL_BIOLOGICAL_STRUCTURE(
        id = 101,
        displayName = "Biological Structure",
        description = "A biological or anatomical structure.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Biological Structure field name",
                "anatomy", "anatomical", "body.?site", "body.?structure",
            ),
        ),
    ),

    MEDICAL_FAMILY_HISTORY(
        id = 102,
        displayName = "Family History",
        description = "A family medical history reference.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName("Family History field name", "family.?history"),
        ),
    ),

    MEDICAL_HISTORY(
        id = 103,
        displayName = "Medical History",
        description = "A patient medical history reference.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Medical History field name",
                "medical.?history", "past.?medical", """\bpmh\b""", "surgical.?history",
            ),
        ),
    ),

    ICD_10_CM_CODE(
        id = 104,
        displayName = "ICD-10-CM Code",
        description = "An ICD-10-CM diagnosis code such as E11.9 or M54.5.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.CODE_FOLD,
        contextTerms = listOf("icd", "dx", "diagnosis", "diagnoses"),
        recognizers = listOf(
            Recognizer(
                name = "IcdCodeRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """\b[A-Z]\d[A-Z0-9]\.[A-Z0-9]{1,4}\b""", 0.6),
                ),
            ),
            Recognizer(
                name = "IcdCategoryCodeRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """\b[A-Z]\d[0-9AB]\b""", 0.2),
                ),
            ),
            Recognizer.forFieldName(
                "ICD-10-CM Code field name",
                "icd", "dx.?code", "diagnosis.?code", "condition.?code", "principal.?dx", "admit.?dx",
            ),
        ),
    ),

    CPT_HCPCS_CODE(
        id = 105,
        displayName = "CPT/HCPCS Code",
        description = "A CPT or HCPCS procedure or supply code such as 99213 or J1100.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.CODE_FOLD,
        contextTerms = listOf("cpt", "hcpcs", "procedure", "px"),
        recognizers = listOf(
            Recognizer(
                name = "CptCodeRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """\b\d{4}[0-9FTU]\b""", 0.2),
                ),
            ),
            Recognizer(
                name = "HcpcsCodeRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """\b[A-V]\d{4}\b""", 0.4),
                ),
            ),
            Recognizer.forFieldName(
                "CPT/HCPCS Code field name",
                "cpt", "hcpcs", "procedure.?code", "px.?code", "service.?code",
            ),
        ),
    ),

    LOINC_CODE(
        id = 106,
        displayName = "LOINC Code",
        description = "A LOINC observation or lab test code such as 2345-7.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.CODE_FOLD,
        contextTerms = listOf("loinc"),
        recognizers = listOf(
            Recognizer(
                name = "LoincCodeRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """\b\d{1,6}-\d\b""", 0.2),
                ),
            ),
            Recognizer.forFieldName("LOINC Code field name", "loinc", "lab.?code", "observation.?code", "test.?code"),
        ),
    ),

    NDC_CODE(
        id = 107,
        displayName = "NDC Code",
        description = "A National Drug Code identifying a drug product, such as 0069-0151-01.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.CODE_FOLD,
        recognizers = listOf(
            Recognizer(
                name = "NdcCodeRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """\b(?:\d{4}-\d{4}-\d{2}|\d{5}-\d{3}-\d{2}|\d{5}-\d{4}-\d|\d{6}-\d{4}-\d{2})\b""",
                        0.5,
                    ),
                ),
            ),
            Recognizer.forFieldName("NDC Code field name", "ndc", "drug.?code", "product.?code"),
        ),
    ),

    SNOMED_CT_CODE(
        id = 108,
        displayName = "SNOMED CT Code",
        description = "A SNOMED CT concept identifier. Bare digits are not recognized in text; assign it by field map" +
            "ping.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.CODE_FOLD,
        recognizers = listOf(
            Recognizer.forFieldName("SNOMED CT Code field name", "snomed", """\bsct\b""", "concept.?id"),
        ),
    ),

    LAB_RESULT(
        id = 109,
        displayName = "Lab Result",
        description = "A laboratory result value or analyte reading such as HbA1c 7.2 or creatinine 1.1.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "LabResultRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\b(?:hba1c|a1c|ldl|hdl|wbc|rbc|hgb|hemoglobin|hematocrit|platelets?|creatinine""" +
                            """|glucose|troponin|psa|egfr|bun|tsh|inr|potassium|sodium|bilirubin)\b\s*[:=]?\s*\d+""" +
                            """(?:\.\d+)?""",
                        0.6,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "Lab Result field name",
                """\blab""", "lab.?result", "test.?result", "analyte", "observation.?value", """\w+ results?$""",
            ),
        ),
    ),

    ALLERGY(
        id = 110,
        displayName = "Allergy",
        description = "An allergy, intolerance, or adverse reaction record.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "AllergyTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf(
                    "allergy", "allergies", "allergic", "nkda", "anaphylaxis", "intolerance", "adverse reaction",
                ),
                termScore = 0.5,
            ),
            Recognizer.forFieldName("Allergy field name", "allerg", "intoleran", "adverse.?reaction"),
        ),
    ),

    IMMUNIZATION(
        id = 111,
        displayName = "Immunization",
        description = "A vaccination or immunization record.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "ImmunizationTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf(
                    "vaccine", "vaccination", "vaccinated", "immunization", "immunisation", "booster", "cvx",
                ),
                termScore = 0.5,
            ),
            Recognizer.forFieldName("Immunization field name", "immuniz", "immunis", "vaccin", """\bcvx\b"""),
        ),
    ),

    CLINICAL_NOTE(
        id = 112,
        displayName = "Clinical Note",
        description = "Free-text clinical narrative such as a progress note, HPI, assessment, or plan. Assigned by fi" +
            "eld mapping; not recognized in text.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Clinical Note field name",
                """\bnote""", "narrative", """\bhpi\b""", "assessment", """plan$""", """\bsoap\b""", "impression",
                "chief.?complaint", "progress",
            ),
        ),
    ),

    MENTAL_HEALTH(
        id = 113,
        displayName = "Mental Health",
        description = "Psychiatric or behavioral health information.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "MentalHealthTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf(
                    "psychiatric", "psychiatry", "depression", "depressive", "anxiety", "bipolar", "schizophrenia",
                    "ptsd", "suicidal", "suicide", "self-harm", "psychotherapy", "psychosis",
                ),
                termScore = 0.5,
            ),
            Recognizer.forFieldName("Mental Health field name", "psych", "mental.?health", "behavioral"),
        ),
    ),

    SUBSTANCE_USE_DISORDER(
        id = 114,
        displayName = "Substance Use Disorder",
        description = "Substance use disorder diagnosis or treatment information.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "SubstanceUseTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf(
                    "substance use", "substance abuse", "opioid use disorder", "alcohol use disorder", "detox",
                    "methadone", "suboxone", "buprenorphine", "naltrexone", "rehab",
                ),
                termScore = 0.5,
            ),
            Recognizer.forFieldName("Substance Use Disorder field name", "substance", """\bsud\b""", "addiction"),
        ),
    ),

    HIV_STATUS(
        id = 115,
        displayName = "HIV Status",
        description = "HIV status, testing, viral load, or treatment information.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "HivTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf("hiv", "aids", "viral load", "cd4", "prep"),
                termScore = 0.5,
            ),
            Recognizer.forFieldName("HIV Status field name", "^hiv\$", "hiv.?status", "viral.?load", "^cd4\$"),
        ),
    ),

    GENETIC(
        id = 116,
        displayName = "Genetic",
        description = "Genetic or genomic test results, variants, and family genetic risk.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "GeneticVariantRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """\brs\d{4,}\b""", 0.6),
                    ScoredPattern("Pattern 2", """\bc\.\d+[ACGT]>[ACGT]\b""", 0.6),
                    ScoredPattern("Pattern 3", """\bp\.[A-Z][a-z]{2}\d+[A-Z][a-z]{2}\b""", 0.6),
                ),
            ),
            Recognizer(
                name = "GeneticTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf(
                    "brca1", "brca2", "genotype", "karyotype", "whole exome", "whole genome", "pathogenic variant",
                    "gene panel",
                ),
                termScore = 0.5,
            ),
            Recognizer.forFieldName(
                "Genetic field name",
                """gene\b""", "gene.?name", "genom", "variant", "genetic",
            ),
        ),
    ),

    REPRODUCTIVE_HEALTH(
        id = 117,
        displayName = "Reproductive Health",
        description = "Pregnancy, fertility, contraception, and other reproductive health information.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "ReproductiveHealthTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf(
                    "pregnant", "pregnancy", "gestation", "gestational", "lmp", "abortion", "miscarriage", "ivf",
                    "contraception", "contraceptive", "fertility", "postpartum",
                ),
                termScore = 0.5,
            ),
            Recognizer.forFieldName(
                "Reproductive Health field name",
                "pregnan", "obstetric", "ob.?gyn", "gestation", "fertility",
            ),
        ),
    ),

    MEDICAL_SIGN_SYMPTOM(
        id = 118,
        displayName = "Sign/Symptom",
        description = "A clinical sign or reported symptom.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName("Sign/Symptom field name", "symptom", "complaint", "finding"),
        ),
    ),

    MEDICAL_DIAGNOSTIC_PROCEDURE(
        id = 119,
        displayName = "Diagnostic Procedure",
        description = "An imaging study, test, or other diagnostic procedure.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Diagnostic Procedure field name",
                "imaging", "radiology", "x.?ray", """\bct\b""", """\bmri\b""", "ultrasound", "biopsy", "endoscop",
            ),
        ),
    ),

    MEDICAL_DOSAGE(
        id = 120,
        displayName = "Dosage",
        description = "A medication dose, frequency, or administration instruction.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName("Dosage field name", "dose", "dosage", """\bsig\b""", "frequency", "route"),
        ),
    ),

    MEDICAL_DEVICE_IMPLANT(
        id = 121,
        displayName = "Device/Implant",
        description = "A medical device or implant associated with a patient, such as a pacemaker or insulin pump. As" +
            "signed by field mapping.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName("Device/Implant field name", "device", "implant", "prosthe"),
        ),
    ),

    SOCIAL_DETERMINANTS(
        id = 122,
        displayName = "Social Determinants",
        description = "Social determinants of health captured clinically, such as housing, food security, or employme" +
            "nt status. Assigned by field mapping.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Social Determinants field name",
                """\bsdoh\b""", "housing", "food.?insecur", "employment.?status",
            ),
        ),
    ),

    DEVICE_UDI_PI(
        id = 123,
        displayName = "Device UDI-PI",
        description = "Production information in a UDI, such as a lot, serial number, or expiration date.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "DeviceUdiPiRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """(?:\(10\)[A-Z0-9]{1,20}|\(17\)\d{6}|\(21\)[A-Z0-9]{1,20})""", 0.8),
                ),
            ),
            Recognizer.forFieldName(
                "Device UDI-PI field name",
                "udi.?pi", "production.?identifier", "lot.?number", "carrier.?aidc", "carrier.?hrf",
            ),
        ),
    ),

    PSYCHOTHERAPY_NOTE(
        id = 124,
        displayName = "Psychotherapy Note",
        description = "A psychotherapy note kept separately from the general medical record.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "PsychotherapyNoteTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf("psychotherapy note", "therapy process note"),
                termScore = 0.7,
            ),
            Recognizer.forFieldName("Psychotherapy Note field name", "psychotherapy.?note", "therapy.?process.?note"),
        ),
    ),

    VIOLENCE_ABUSE(
        id = 125,
        displayName = "Violence or Abuse",
        description = "Information about violence, abuse, neglect, or exploitation.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "ViolenceAbuseTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf(
                    "domestic violence", "intimate partner violence", "child abuse", "sexual abuse", "elder abuse",
                ),
                termScore = 0.7,
            ),
            Recognizer.forFieldName(
                "Violence or Abuse field name",
                "domestic.?violence", "partner.?violence", "abuse.?history", "neglect.?history",
            ),
        ),
    ),

    SEXUAL_HEALTH(
        id = 126,
        displayName = "Sexual Health",
        description = "Sexual health history, assessment, counseling, or treatment information.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "SexualHealthTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf("sexual health", "sexual history", "sexual activity", "safer sex counseling"),
                termScore = 0.6,
            ),
            Recognizer.forFieldName(
                "Sexual Health field name",
                "sexual.?health", "sexual.?history", "sexual.?activity",
            ),
        ),
    ),

    STI_STATUS(
        id = 127,
        displayName = "STI Status",
        description = "Sexually transmitted infection status, testing, or treatment information.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "StiTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf(
                    "sexually transmitted infection", "syphilis", "gonorrhea", "chlamydia", "genital herpes", "hpv",
                ),
                termScore = 0.5,
            ),
            Recognizer.forFieldName("STI Status field name", "^sti\$", "sti.?status", "std.?status"),
        ),
    ),

    ADVERSE_EVENT(
        id = 128,
        displayName = "Adverse Event",
        description = "An adverse clinical event, safety incident, or suspected treatment harm.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "AdverseEventTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf("adverse event", "serious adverse event", "sentinel event", "medication error"),
                termScore = 0.6,
            ),
            Recognizer.forFieldName("Adverse Event field name", "adverse.?event", "safety.?event", "sentinel.?event"),
        ),
    ),

    TOBACCO_NICOTINE_USE(
        id = 129,
        displayName = "Tobacco or Nicotine Use",
        description = "Tobacco or nicotine use, exposure, cessation, or treatment information.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "TobaccoNicotineTermRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf(
                    "tobacco use", "nicotine use", "smoking status", "vaping", "smokeless tobacco", "smoker", "smokes",
                    "cigarettes", "nicotine replacement", "nicotine patch", "pack-years",
                ),
                termScore = 0.6,
            ),
            Recognizer.forFieldName(
                "Tobacco or Nicotine Use field name",
                "tobacco.?use", "nicotine.?use", "smoking.?status", "vaping.?status",
            ),
        ),
    ),

    RXNORM_CODE(
        id = 130,
        displayName = "RxNorm Code",
        description = "An RxNorm concept identifier for a medication.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.CODE_FOLD,
        recognizers = listOf(
            Recognizer.forFieldName("RxNorm Code field name", "rxnorm", "rx.?cui"),
        ),
    ),

    CVX_CODE(
        id = 131,
        displayName = "CVX Code",
        description = "A CDC CVX code for a vaccine product.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.CODE_FOLD,
        recognizers = listOf(
            Recognizer.forFieldName("CVX Code field name", "cvx.?code", "vaccine.?code"),
        ),
    ),

    UCUM_CODE(
        id = 132,
        displayName = "UCUM Code",
        description = "A Unified Code for Units of Measure.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName("UCUM Code field name", "ucum", "unit.?code"),
        ),
    ),

    ICD_10_PCS_CODE(
        id = 133,
        displayName = "ICD-10-PCS Code",
        description = "An ICD-10-PCS inpatient procedure code.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.CODE_FOLD,
        recognizers = listOf(
            Recognizer(
                name = "Icd10PcsLabelRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\bICD(?:-?10)?-?PCS\)?\s*(?:code)?\s*[:=]?\s*[0-9A-HJ-NP-Z]{7}\b""",
                        0.8,
                    ),
                ),
            ),
            Recognizer.forFieldName("ICD-10-PCS Code field name", "icd.?10.?pcs", "pcs.?code"),
        ),
    ),

    CDT_CODE(
        id = 134,
        displayName = "CDT Code",
        description = "A Current Dental Terminology procedure code.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.CODE_FOLD,
        recognizers = listOf(
            Recognizer.forFieldName("CDT Code field name", "cdt.?code", "dental.?procedure.?code"),
        ),
    ),

    // Secrets and other data not about one person
    GENDER_IDENTITY(
        id = 135,
        displayName = "Gender Identity",
        description = "A person's gender identity.",
        category = DataCategory.DEMOGRAPHIC,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "GenderValueRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        "(?x)\n" +
                            "                        \\b(?:female|male|woman|man|non[-\\s]?binary|transgender|\n" +
                            """                        cisgender|genderqueer|agender|intersex)\b""",
                        0.85,
                    ),
                ),
            ),
            Recognizer(
                name = "GenderValueRecognizer terms",
                kind = RecognizerKind.DENY_LIST,
                terms = listOf(
                    "female", "male", "woman", "man", "nonbinary", "non-binary", "transgender", "cisgender",
                    "genderqueer", "agender", "intersex",
                ),
                termScore = 0.85,
            ),
            Recognizer(
                name = "GenderFieldRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        "(?x)\n" +
                            "                        \\b(?:gender|sex)\\s*[:=]\\s*(?:f|m|x|female|male|woman|man|\n" +
                            """                        non[-\s]?binary|transgender|cisgender|genderqueer|agender|""" +
                            """intersex)\b""",
                        0.9,
                    ),
                ),
            ),
            Recognizer.forFieldName("Gender Identity field name", "^gender\$", "gender.?identity"),
        ),
    ),


    AWS_ACCESS_KEY_ID(
        id = 137,
        displayName = "AWS Access Key ID",
        description = "An AWS access key identifier used with an AWS secret access key.",
        category = DataCategory.SECRET,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "AwsAccessKeyIdRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """\b(?:A3T[A-Z0-9]|AKIA|AGPA|AIDA|AROA|AIPA|ANPA|ANVA|ASIA)[A-Z0-9]{16}\b""",
                        0.95,
                    ),
                ),
            ),
            Recognizer.forFieldName("AWS Access Key ID field name", "aws.?access.?key", "aws.?access.?key.?id"),
        ),
    ),

    AWS_SECRET_ACCESS_KEY(
        id = 138,
        displayName = "AWS Secret Access Key",
        description = "An AWS secret access key value or assignment.",
        category = DataCategory.SECRET,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "AwsSecretAccessKeyRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        "(?i)\\baws(?:_|-|\\s*)secret(?:_|-|\\s*)access(?:_|-|\\s*)key\\b\\s*[:=]\\s*['\"]?([A-Za-z" +
                            "0-9/+=]{40})['\"]?",
                        0.9,
                    ),
                    ScoredPattern(
                        "Pattern 2",
                        "(?i)\\baws_secret_access_key\\b\\s*=\\s*['\"]?([A-Za-z0-9/+=]{40})['\"]?",
                        0.9,
                    ),
                ),
            ),
            Recognizer.forFieldName("AWS Secret Access Key field name", "aws.?secret.?access.?key", "aws.?secret"),
        ),
    ),

    PRIVATE_KEY(
        id = 139,
        displayName = "Private Key",
        description = "A PEM encoded private key block.",
        category = DataCategory.SECRET,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "PrivateKeyBlockRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """-----BEGIN (?:RSA |DSA |EC |OPENSSH |PGP )?PRIVATE KEY-----[\s\S]+?-----END (?:RSA |DS""" +
                            "A |EC |OPENSSH |PGP )?PRIVATE KEY-----",
                        0.99,
                    ),
                ),
            ),
            Recognizer.forFieldName("Private Key field name", "private.?key"),
        ),
    ),

    SSH_PRIVATE_KEY(
        id = 140,
        displayName = "SSH Private Key",
        description = "An OpenSSH private key block.",
        category = DataCategory.SECRET,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "SshPrivateKeyRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """-----BEGIN OPENSSH PRIVATE KEY-----[\s\S]+?-----END OPENSSH PRIVATE KEY-----""",
                        0.99,
                    ),
                ),
            ),
            Recognizer.forFieldName("SSH Private Key field name", "ssh.?private.?key"),
        ),
    ),

    JWT(
        id = 141,
        displayName = "JWT",
        description = "A JSON Web Token.",
        category = DataCategory.SECRET,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "JwtRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b""",
                        0.9,
                    ),
                ),
            ),
            Recognizer.forFieldName("JWT field name", "jwt", "json.?web.?token"),
        ),
    ),

    BEARER_TOKEN(
        id = 142,
        displayName = "Bearer Token",
        description = "An OAuth or HTTP Authorization bearer token.",
        category = DataCategory.SECRET,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "BearerTokenRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\bauthorization\s*:\s*bearer\s+[A-Za-z0-9._~+/=-]{20,}\b""",
                        0.85,
                    ),
                ),
            ),
            Recognizer.forFieldName("Bearer Token field name", "bearer.?token", "authorization"),
        ),
    ),

    API_KEY(
        id = 143,
        displayName = "API Key",
        description = "An API key, client secret, access token, or similar credential assignment.",
        category = DataCategory.SECRET,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "ApiKeyAssignmentRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\b(?:api[_-]?key|access[_-]?token|client[_-]?secret|secret[_-]?key|auth[_-]?token)""" +
                            "\\b\\s*[:=]\\s*['\"]?[A-Za-z0-9._~+/=-]{16,}['\"]?",
                        0.8,
                    ),
                ),
            ),
            Recognizer.forFieldName(
                "API Key field name",
                "api.?key", "access.?token", "client.?secret", "secret.?key", "auth.?token",
            ),
        ),
    ),

    GITHUB_TOKEN(
        id = 144,
        displayName = "GitHub Token",
        description = "A GitHub personal access, OAuth, app, refresh, or fine-grained token.",
        category = DataCategory.SECRET,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer(
                name = "GitHubTokenRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern("Pattern 1", """\b(?:ghp|gho|ghu|ghs|ghr|github_pat)_[A-Za-z0-9_]{20,}\b""", 0.95),
                ),
            ),
            Recognizer.forFieldName("GitHub Token field name", "github.?token", "github.?pat"),
        ),
    ),

    MEDICAL_RECORD_NUMBER(
        id = 145,
        displayName = "Medical Record Number",
        description = "A facility-assigned medical record number identifying a patient chart.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = true,
        normalizationRule = NormalizationRule.IDENTIFIER_FOLD,
        contextTerms = listOf("mrn", "medical record number", "patient identifier"),
        recognizers = listOf(
            Recognizer(
                name = "MedicalRecordNumberPrefixRecognizer",
                kind = RecognizerKind.PATTERN,
                patterns = listOf(
                    ScoredPattern(
                        "Pattern 1",
                        """(?i)\bMRN\s*[-:#]?\s*(?=[A-Z0-9-]{0,14}\d)(?<value>[A-Z0-9][A-Z0-9-]{3,14})\b""",
                        0.85,
                    ),
                    ScoredPattern(
                        "Pattern 2",
                        """(?i)\bmedical\s+record\s+(?:number|no\.?|#)\s*[-:#]?\s*(?=[A-Z0-9-]{0,14}\d)""" +
                            """(?<value>[A-Z0-9][A-Z0-9-]{3,14})\b""",
                        0.85,
                    ),
                ),
            ),
            Recognizer.forFieldName("Medical Record Number field name", "mrn", "medical.?record", "chart.?number"),
        ),
    ),

    METADATA(
        id = 146,
        displayName = "Metadata",
        description = "Metadata about another set of data, such as source, version, creation time, update time, prove" +
            "nance, or system bookkeeping values.",
        category = DataCategory.OTHER,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
        recognizers = listOf(
            Recognizer.forFieldName(
                "Metadata field name",
                "^meta\$", "^metadata\$", "^source\$", "^version\$", "provenance",
            ),
        ),
    ),

    // Catch-alls, one per broad kind of data. They have no recognizers.
    OTHER_CLASSIFICATION(
        id = 147,
        displayName = "Other Data Classification",
        description = "Data Classification data not covered by a more specific information type. Not recognized autom" +
            "atically; assign it by field mapping or manually.",
        category = DataCategory.CLASSIFICATION,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_DIRECT_IDENTITY(
        id = 148,
        displayName = "Other Direct Identity",
        description = "Direct Identity data not covered by a more specific information type. Not recognized automatic" +
            "ally; assign it by field mapping or manually.",
        category = DataCategory.DIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_INDIRECT_IDENTITY(
        id = 149,
        displayName = "Other Indirect Identity",
        description = "Indirect Identity data not covered by a more specific information type. Not recognized automat" +
            "ically; assign it by field mapping or manually.",
        category = DataCategory.INDIRECT_IDENTITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_DEMOGRAPHIC(
        id = 150,
        displayName = "Other Demographic",
        description = "Demographic data not covered by a more specific information type. Not recognized automatically" +
            "; assign it by field mapping or manually.",
        category = DataCategory.DEMOGRAPHIC,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_CLINICAL(
        id = 151,
        displayName = "Other Clinical",
        description = "Clinical data not covered by a more specific information type. Not recognized automatically; a" +
            "ssign it by field mapping or manually.",
        category = DataCategory.CLINICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_FINANCIAL(
        id = 152,
        displayName = "Other Financial",
        description = "Financial data not covered by a more specific information type. Not recognized automatically; " +
            "assign it by field mapping or manually.",
        category = DataCategory.FINANCIAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_LEGAL(
        id = 153,
        displayName = "Other Legal",
        description = "Legal data not covered by a more specific information type. Not recognized automatically; assi" +
            "gn it by field mapping or manually.",
        category = DataCategory.LEGAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_SECRET(
        id = 154,
        displayName = "Other Secret",
        description = "Secret data not covered by a more specific information type. Not recognized automatically; ass" +
            "ign it by field mapping or manually.",
        category = DataCategory.SECRET,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_SECURITY(
        id = 155,
        displayName = "Other Security",
        description = "Security data not covered by a more specific information type. Not recognized automatically; a" +
            "ssign it by field mapping or manually.",
        category = DataCategory.SECURITY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_OPERATIONAL(
        id = 156,
        displayName = "Other Operational",
        description = "Operational data not covered by a more specific information type. Not recognized automatically" +
            "; assign it by field mapping or manually.",
        category = DataCategory.OPERATIONAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_TECHNICAL(
        id = 157,
        displayName = "Other Technical",
        description = "Technical data not covered by a more specific information type. Not recognized automatically; " +
            "assign it by field mapping or manually.",
        category = DataCategory.TECHNICAL,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_TELEMETRY(
        id = 158,
        displayName = "Other Telemetry",
        description = "Telemetry data not covered by a more specific information type. Not recognized automatically; " +
            "assign it by field mapping or manually.",
        category = DataCategory.TELEMETRY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    OTHER_INTELLECTUAL_PROPERTY(
        id = 159,
        displayName = "Other Intellectual Property",
        description = "Intellectual Property data not covered by a more specific information type. Not recognized aut" +
            "omatically; assign it by field mapping or manually.",
        category = DataCategory.INTELLECTUAL_PROPERTY,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),

    UNCATEGORIZED(
        id = 160,
        displayName = "Uncategorized",
        description = "Data that fits no category. Not recognized automatically; assign it by field mapping or manual" +
            "ly.",
        category = DataCategory.OTHER,
        searchable = false,
        normalizationRule = NormalizationRule.EXACT,
    ),
    ;

    private fun toDataType(): DataType {
        return DataType(displayName, description, searchable, normalizationRule, template = this, category = category)
    }

    companion object : DataEnumColumnType<DataTypeTemplate>() {
        /**
         * Creates a data type for each of [templates] that has none yet and returns the data types of all of
         * them. A data type created earlier is returned as it is now, including a name an administrator changed.
         */
        fun install(templates: Collection<DataTypeTemplate>, actor: ResourceRef): List<DataType> {
            return db {
                val installed = DataType.findWhere(DataType.template inList templates).associateBy { it.template }
                val dataTypes = mutableListOf<DataType>()
                for (template in templates) {
                    dataTypes += installed[template]
                        ?: DataType.create(template.toDataType(), actor)
                }
                dataTypes
            }
        }
    }
}
