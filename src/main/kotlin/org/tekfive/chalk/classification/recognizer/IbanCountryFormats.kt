package org.tekfive.chalk.classification.recognizer

/**
 * Presidio `iban_patterns.regex_per_country`, expressed as character classes instead of
 * regexes: after the country code and two check digits, `n` is a digit, `a` an upper-case
 * letter, `c` an ASCII letter or digit, `0` a literal zero. Spaces are already stripped.
 *
 * The source matches with `re.match` and no end anchor, so the format only has to fit a
 * prefix of the IBAN; that leniency is kept, including the source's own short PT and QA
 * lengths.
 */
internal object IbanCountryFormats {
    private const val COUNTRY_LENGTH = 2
    private const val CHECK_DIGITS = "n2"

    private val bodies = mapOf(
        "AL" to "n8 c16",
        "AD" to "n8 c12",
        "AT" to "n16",
        "AZ" to "c4 n20",
        "BH" to "a4 c14",
        "BY" to "c4 n4 c16",
        "BE" to "n12",
        "BA" to "n16",
        "BR" to "n23 a1 c1",
        "BG" to "a4 n6 c8",
        "CR" to "0 n17",
        "HR" to "n17",
        "CY" to "n8 c16",
        "CZ" to "n20",
        "DK" to "n14",
        "DO" to "a4 n20",
        "TL" to "n19",
        "EE" to "n16",
        "FO" to "n14",
        "FI" to "n14",
        "FR" to "n10 c11 n2",
        "GE" to "c2 n16",
        "DE" to "n18",
        "GI" to "a4 c15",
        "GR" to "n7 c16",
        "GL" to "n14",
        "GT" to "c24",
        "HU" to "n24",
        "IS" to "n22",
        "IE" to "c4 n14",
        "IL" to "n19",
        "IT" to "a1 n10 c12",
        "JO" to "a4 n22",
        "KZ" to "n3 c13",
        "XK" to "n16",
        "KW" to "a4 c22",
        "LV" to "a4 c13",
        "LB" to "n4 c20",
        "LI" to "n5 c12",
        "LT" to "n16",
        "LU" to "n3 c13",
        "MT" to "a4 n5 c18",
        "MR" to "n23",
        "MU" to "a4 n19 a1",
        "MD" to "c20",
        "MC" to "n10 c11 n2",
        "ME" to "n18",
        "NL" to "a4 n10",
        "MK" to "n3 c10 n2",
        "NO" to "n11",
        "PK" to "c4 n16",
        "PS" to "c4 n17",
        "PL" to "n24",
        "PT" to "n17",
        "QA" to "a4 c17",
        "RO" to "a4 c16",
        "SM" to "a1 n10 c12",
        "SA" to "n2 c18",
        "RS" to "n18",
        "SK" to "n20",
        "SI" to "n15",
        "ES" to "n20",
        "SE" to "n20",
        "CH" to "n5 c12",
        "TN" to "n20",
        "TR" to "n5 c17",
        "AE" to "n19",
        "GB" to "a4 n14",
        "VA" to "n18",
        "VG" to "c4 n16",
        "EG" to "n25",
        "IQ" to "a4 n15",
        "LY" to "n21",
        "LC" to "a4 c24",
        "SC" to "a4 n20 a3",
        "UA" to "n6 c19",
    )

    /** One class character per IBAN position after the country code, e.g. "nnnnnnnnnnnnnnnnnnnn" for DE. */
    private val formats: Map<String, String> = bodies.mapValues { (_, body) -> expand("$CHECK_DIGITS $body") }

    /** Whether [iban] starts with a known country code and its format fits the following characters. */
    fun matchesPrefix(iban: String): Boolean {
        if (iban.length < COUNTRY_LENGTH) {
            return false
        }

        val format = formats[iban.substring(0, COUNTRY_LENGTH)]

            ?: return false
        if (iban.length < COUNTRY_LENGTH + format.length) {
            return false
        }

        for (i in format.indices) {
            if (!accepts(format[i], iban[COUNTRY_LENGTH + i])) {
                return false
            }
        }

        return true
    }

    private fun accepts(kind: Char, ch: Char): Boolean {
        return when (kind) {
            'n' -> ch in '0'..'9'
            'a' -> ch in 'A'..'Z'
            'c' -> ch in '0'..'9' || ch in 'A'..'Z' || ch in 'a'..'z'
            '0' -> ch == '0'
            else -> throw IllegalStateException("Unknown IBAN format class '$kind'")
        }
    }

    /** "n8 c16" becomes eight n and sixteen c; a bare "0" stays one literal zero. */
    private fun expand(spec: String): String {
        val expanded = StringBuilder()
        for (token in spec.split(' ')) {
            if (token == "0") {
                expanded.append('0')
                continue
            }

            val count = token.substring(1).toInt()
            repeat(count) { expanded.append(token[0]) }
        }

        return expanded.toString()
    }
}
