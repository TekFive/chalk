package org.tekfive.chalk.anonymization

import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.recognizer.ValidationOutcome
import org.tekfive.chalk.classification.recognizer.Validator
import java.util.Random

/**
 * Made-up values for the data types that have a range no real value comes from, so a value from here cannot be a
 * real person's.
 *
 * These ranges are set aside for made-up values by the body that runs them:
 *
 * | Data type | Range |
 * | --- | --- |
 * | US Social Security number | Area 900 to 999 is never issued, and groups 10 to 49 are not tax ID numbers either. |
 * | Phone number | 555-0100 to 555-0199 is kept for made-up numbers in every North American area code. |
 * | Email address, URL | `example.com` is reserved for examples. |
 * | IP address | 192.0.2.0/24, 198.51.100.0/24 and 203.0.113.0/24 are reserved for documentation. |
 * | UK NHS number | Numbers that begin 999 are kept for test data and are never issued. |
 *
 * These have no range set aside for made-up values. The ranges below are ones nobody issues from today, which
 * the body that runs them could open later:
 *
 * | Data type | Range |
 * | --- | --- |
 * | Payment card number | Numbers that begin 99. A card that begins 9 names a country next, and no country is 9xx. |
 * | US bank routing number | First two digits the routing number policy holds back for future use. |
 * | US National Provider Identifier | A first digit of 9. Identifiers are issued with a first digit of 1 or 2. |
 *
 * A number with a check digit gets the one the library's own validator accepts, so it still passes a checksum.
 */
internal object ReservedValues : SyntheticValueSource {
    private const val SSN_DIGITS = 9
    private const val PHONE_DIGITS = 10
    private const val DECIMAL_DIGITS = 10
    private const val HEX_CHARACTERS = 8
    private const val CARD_DIGITS = 16
    private const val CARD_PREFIX = "99"
    private const val NHS_PREFIX = "999"
    private const val NHS_DIGITS = 10
    private const val NPI_PREFIX = "9"
    private const val NPI_DIGITS = 10
    private const val ROUTING_DIGITS = 9
    private const val CHECK_DIGIT_DRAWS = 20
    private val CARD_LENGTHS = 13..19
    private val DOCUMENTATION_NETWORKS = listOf("192.0.2", "198.51.100", "203.0.113")

    /** The first two digits of a routing number that the policy holds back for future use. */
    private val UNUSED_ROUTING_PREFIXES = (13..20) + (33..39) + (73..79) + (81..89)

    override fun generate(request: SyntheticRequest): String? {
        val random = Random(request.seed)
        return when (request.template) {
            DataTypeTemplate.US_SSN -> written(ssnDigits(random), request, "999-99-9999")
            DataTypeTemplate.PHONE_NUMBER -> written(phoneDigits(random), request, "999-999-9999")
            DataTypeTemplate.EMAIL_ADDRESS -> "user-${hex(random)}@example.com"
            DataTypeTemplate.URL -> "https://example.com/${hex(random)}"
            DataTypeTemplate.CREDIT_CARD -> cardNumber(random, request)
            DataTypeTemplate.UK_NHS -> {
                val digits = checked(random, NHS_PREFIX, NHS_DIGITS, Validator.NHS_MOD11)
                written(digits, request, "999 999 9999")
            }
            DataTypeTemplate.US_NPI -> {
                val digits = checked(random, NPI_PREFIX, NPI_DIGITS, Validator.NPI_LUHN)
                written(digits, request, "9999999999")
            }
            DataTypeTemplate.ABA_ROUTING_NUMBER -> {
                val prefix = UNUSED_ROUTING_PREFIXES[random.nextInt(UNUSED_ROUTING_PREFIXES.size)]
                val digits = checked(random, prefix.toString(), ROUTING_DIGITS, Validator.ABA_CHECKSUM)
                written(digits, request, "999999999")
            }
            DataTypeTemplate.IP_ADDRESS -> {
                val network = DOCUMENTATION_NETWORKS[random.nextInt(DOCUMENTATION_NETWORKS.size)]
                "$network.${1 + random.nextInt(254)}"
            }
            else -> null
        }
    }

    private fun ssnDigits(random: Random): String {
        val area = 900 + random.nextInt(100)
        val group = 10 + random.nextInt(40)
        val serial = 1 + random.nextInt(9999)
        return "$area$group${serial.toString().padStart(4, '0')}"
    }

    private fun phoneDigits(random: Random): String {
        // An area code begins with 2 to 9, and its second and third digits are not both 1.
        val area = 200 + random.nextInt(800)
        val usable = if (area % 100 == 11) {
            area + 1
        } else {
            area
        }
        val line = 100 + random.nextInt(100)
        return "${usable}5550$line"
    }

    /** A card number as long as the original, so a 15-digit card stays one. */
    private fun cardNumber(random: Random, request: SyntheticRequest): String? {
        val originalDigits = request.shape.pattern.count { it == '9' }
        val length = if (originalDigits in CARD_LENGTHS) {
            originalDigits
        } else {
            CARD_DIGITS
        }
        val digits = checked(random, CARD_PREFIX, length, Validator.LUHN)
        return written(digits, request, "9999 9999 9999 9999")
    }

    /**
     * A number of [length] digits that begins with [prefix] and ends in the check digit [validator] accepts. Null
     * when no draw has one, which leaves the original to a pseudonym.
     */
    private fun checked(random: Random, prefix: String, length: Int, validator: Validator): String? {
        // Some bodies have no valid check digit: one NHS body in eleven, and an NPI of one repeated digit.
        for (draw in 0..<CHECK_DIGIT_DRAWS) {
            val body = StringBuilder(prefix)
            while (body.length < length - 1) {
                body.append(random.nextInt(DECIMAL_DIGITS))
            }
            for (checkDigit in 0..<DECIMAL_DIGITS) {
                val number = "$body$checkDigit"
                if (validator.validate(number) != ValidationOutcome.INVALID) {
                    return number
                }
            }
        }
        return null
    }

    private fun hex(random: Random): String {
        val value = random.nextLong() and 0xFFFFFFFFL
        return value.toString(16).padStart(HEX_CHARACTERS, '0')
    }

    /**
     * Writes [digits] the way the original was written, with its spaces and punctuation, when the original had
     * that many digits and no letters. Otherwise in the [usual] form. A value that must stay a number gets the
     * digits alone.
     */
    private fun written(digits: String?, request: SyntheticRequest, usual: String): String? {
        if (digits == null) {
            return null
        }
        if (request.type == ValueType.NUMBER) {
            return digits
        }
        val pattern = request.shape.pattern
        val fits = pattern.count { it == '9' } == digits.length && pattern.none { it == 'a' }
        val form = if (fits) {
            pattern
        } else {
            usual
        }
        val result = StringBuilder(form.length)
        var next = 0
        for (character in form) {
            if (character == '9') {
                result.append(digits[next])
                next++
            } else {
                result.append(character)
            }
        }
        return result.toString()
    }
}
