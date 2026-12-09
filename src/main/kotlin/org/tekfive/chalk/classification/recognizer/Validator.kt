package org.tekfive.chalk.classification.recognizer

/** What a [Validator] says about the text a pattern matched. */
enum class ValidationOutcome {
    /** The text passes a check that random text would fail, so the match is certain. */
    VALID,

    /** The text cannot be a value of the data type, so the match is dropped. */
    INVALID,

    /** The check found nothing wrong but proves nothing, so the pattern's own score stands. */
    NOT_APPLICABLE,
}

/** A check applied to the text a pattern matched. */
enum class Validator {
    /** The Luhn checksum that payment card numbers carry. */
    LUHN,

    /** The Luhn checksum of a US National Provider Identifier, which is computed with a fixed prefix. */
    NPI_LUHN,

    /** The rules that rule out number combinations never issued as a US Social Security number. */
    SSN_RULES,

    /** The mod 97 check digits of an IBAN, and the layout its country uses. */
    IBAN_MOD97,

    /** The checksum inside a Bitcoin address. */
    BASE58_CHECK,

    /** Whether the text reads as an IPv4 or IPv6 address. */
    IP_PARSE,

    /** The mod 11 check digit of a UK NHS number. */
    NHS_MOD11,

    /** The check digit of a US bank routing number. It rules numbers out and proves none. */
    ABA_CHECKSUM,

    /** Rules out hardware addresses that are all zeros or the broadcast address. */
    MAC_RULES,

    /** The check digit of a US DEA registration number. */
    DEA_CHECKSUM,
    ;

    fun validate(matched: String): ValidationOutcome {
        return when (this) {
            LUHN -> LuhnChecksum.validate(matched)
            NPI_LUHN -> NpiChecksum.validate(matched)
            SSN_RULES -> SsnRules.validate(matched)
            IBAN_MOD97 -> IbanChecksum.validate(matched)
            BASE58_CHECK -> Base58Check.validate(matched)
            IP_PARSE -> IpParse.validate(matched)
            NHS_MOD11 -> NhsChecksum.validate(matched)
            ABA_CHECKSUM -> AbaChecksum.validate(matched)
            MAC_RULES -> MacRules.validate(matched)
            DEA_CHECKSUM -> DeaChecksum.validate(matched)
        }
    }
}
