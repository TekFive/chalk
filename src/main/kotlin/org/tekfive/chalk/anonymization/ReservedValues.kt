package org.tekfive.chalk.anonymization

import org.tekfive.chalk.classification.DataTypeTemplate
import java.util.Random

/**
 * Made-up values for the data types that have a range set aside for values that belong to nobody, so a value from
 * here cannot be a real person's.
 *
 * | Data type | Range |
 * | --- | --- |
 * | US Social Security number | Area 900 to 999 is never issued, and groups 10 to 49 are not tax ID numbers either. |
 * | Phone number | 555-0100 to 555-0199 is kept for made-up numbers in every North American area code. |
 * | Email address, URL | `example.com` is reserved for examples. |
 * | IP address | 192.0.2.0/24, 198.51.100.0/24 and 203.0.113.0/24 are reserved for documentation. |
 */
internal object ReservedValues : SyntheticValueSource {
    private const val SSN_DIGITS = 9
    private const val PHONE_DIGITS = 10
    private const val HEX_CHARACTERS = 8
    private val DOCUMENTATION_NETWORKS = listOf("192.0.2", "198.51.100", "203.0.113")

    override fun generate(request: SyntheticRequest): String? {
        val random = Random(request.seed)
        return when (request.template) {
            DataTypeTemplate.US_SSN -> written(ssnDigits(random), request, "999-99-9999")
            DataTypeTemplate.PHONE_NUMBER -> written(phoneDigits(random), request, "999-999-9999")
            DataTypeTemplate.EMAIL_ADDRESS -> "user-${hex(random)}@example.com"
            DataTypeTemplate.URL -> "https://example.com/${hex(random)}"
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

    private fun hex(random: Random): String {
        val value = random.nextLong() and 0xFFFFFFFFL
        return value.toString(16).padStart(HEX_CHARACTERS, '0')
    }

    /**
     * Writes [digits] the way the original was written, with its spaces and punctuation, when the original had
     * that many digits and no letters. Otherwise in the [usual] form. A value that must stay a number gets the
     * digits alone.
     */
    private fun written(digits: String, request: SyntheticRequest, usual: String): String {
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
