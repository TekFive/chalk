package org.tekfive.chalk.classification.recognizer

/**
 * Presidio `IpRecognizer.invalidate_result`, invalidate only: text that Python's
 * `ipaddress.ip_interface` rejects is INVALID, anything it accepts is NOT_APPLICABLE.
 *
 * The parsing rules below mirror `ipaddress` rather than `InetAddress.ofLiteral`, which
 * accepts `01.2.3.4`, `1.2.3`, and `[::1]` and rejects `%scope` suffixes. Only a numeric
 * prefix length is accepted after `/`; the seeded patterns never emit a dotted netmask.
 */
internal object IpParse {
    private const val IPV4_OCTETS = 4
    private const val IPV4_OCTET_MAX = 255
    private const val IPV4_OCTET_MAX_DIGITS = 3
    private const val IPV4_MAX_PREFIX = 32

    private const val IPV6_HEXTETS = 8
    private const val IPV6_HEXTET_MAX_DIGITS = 4
    private const val IPV6_MIN_PARTS = 3
    private const val IPV6_MAX_PREFIX = 128

    fun validate(matched: String): ValidationOutcome {
        return if (isInterface(matched)) {
            ValidationOutcome.NOT_APPLICABLE
        } else {
            ValidationOutcome.INVALID
        }
    }

    private fun isInterface(text: String): Boolean {
        val parts = text.split('/')
        if (parts.size > 2) {
            return false
        }

        val address = parts[0]
        val isIpv6 = address.contains(':')
        val isAddress = if (isIpv6) {
            isIpv6(address)
        } else {
            isIpv4(address)
        }
        if (!isAddress) {
            return false
        }

        if (parts.size == 1) {
            return true
        }

        val prefix = parts[1]
        if (prefix.isEmpty() || !prefix.all { it in '0'..'9' }) {
            return false
        }

        val prefixLength = prefix.toIntOrNull()

            ?: return false
        return prefixLength <= if (isIpv6) {
            IPV6_MAX_PREFIX
        } else {
            IPV4_MAX_PREFIX
        }
    }

    /** Four octets of ASCII digits, no leading zeros, each at most 255. */
    private fun isIpv4(address: String): Boolean {
        val octets = address.split('.')
        if (octets.size != IPV4_OCTETS) {
            return false
        }

        for (octet in octets) {
            if (octet.isEmpty() || octet.length > IPV4_OCTET_MAX_DIGITS || !octet.all { it in '0'..'9' }) {
                return false
            }

            if (octet.length > 1 && octet[0] == '0') {
                return false
            }

            if (octet.toInt() > IPV4_OCTET_MAX) {
                return false
            }
        }

        return true
    }

    /** Colon groups with at most one `::`, an optional trailing dotted quad, and an optional `%scope`. */
    private fun isIpv6(address: String): Boolean {
        val scopeSeparator = address.indexOf('%')
        var unscoped = address
        if (scopeSeparator >= 0) {
            val scope = address.substring(scopeSeparator + 1)
            if (scope.isEmpty() || scope.contains('%')) {
                return false
            }

            unscoped = address.substring(0, scopeSeparator)
        }

        val parts = unscoped.split(':').toMutableList()
        if (parts.size < IPV6_MIN_PARTS) {
            return false
        }

        // An embedded IPv4 tail such as ::ffff:1.2.3.4 stands for two hextets.
        if (parts.last().contains('.')) {
            if (!isIpv4(parts.removeLast())) {
                return false
            }

            parts += "0"
            parts += "0"
        }

        if (parts.size > IPV6_HEXTETS + 1) {
            return false
        }

        var skipIndex = -1
        for (i in 1 until parts.size - 1) {
            if (parts[i].isNotEmpty()) {
                continue
            }

            if (skipIndex >= 0) {
                return false
            }

            skipIndex = i
        }

        if (skipIndex < 0) {
            if (parts.size != IPV6_HEXTETS || parts.first().isEmpty() || parts.last().isEmpty()) {
                return false
            }
        } else {
            var high = skipIndex
            var low = parts.size - skipIndex - 1
            if (parts.first().isEmpty()) {
                high--
                if (high != 0) {
                    return false
                }
            }

            if (parts.last().isEmpty()) {
                low--
                if (low != 0) {
                    return false
                }
            }

            if (IPV6_HEXTETS - (high + low) < 1) {
                return false
            }
        }

        for (part in parts) {
            if (part.isEmpty()) {
                continue
            }

            if (part.length > IPV6_HEXTET_MAX_DIGITS || !part.all { isHexDigit(it) }) {
                return false
            }
        }

        return true
    }

    private fun isHexDigit(ch: Char): Boolean {
        return ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
    }
}
