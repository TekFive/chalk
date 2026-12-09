package org.tekfive.chalk.audit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.tekfive.jfk.Json
import org.tekfive.jfk.JsonObject

class CanonicalJsonTest {
    private fun encode(json: String): String {
        return String(CanonicalJson.encode(Json.parse(json)), Charsets.UTF_8)
    }

    @Test
    fun `keys are sorted and whitespace is dropped at every depth`() {
        val encoded = encode("""{ "b": [ 3, {"z": true, "a": null} ], "a": "x", "B": -7 }""")

        assertEquals("""{"B":-7,"a":"x","b":[3,{"a":null,"z":true}]}""", encoded)
    }

    @Test
    fun `keys sort by UTF-16 code unit as RFC 8785 requires`() {
        // The expected order is the sorting example in RFC 8785 section 3.2.3.
        val encoded = encode(
            """{"\u20ac":1,"\r":2,"\ufb33":3,"1":4,"\ud83d\ude00":5,"\u0080":6,"\u00f6":7}""",
        )

        assertEquals("{\"\\r\":2,\"1\":4,\"\u0080\":6,\"\u00f6\":7,\"\u20ac\":1,\"\ud83d\ude00\":5,\"\ufb33\":3}", encoded)
    }

    @Test
    fun `control characters are escaped and other characters are written as they are`() {
        val value = JsonObject(mapOf("k" to "a\"b\\c\n\t\u0001\u001f/é€"))

        val encoded = String(CanonicalJson.encode(value), Charsets.UTF_8)

        assertEquals("{\"k\":\"a\\\"b\\\\c\\n\\t\\u0001\\u001f/é€\"}", encoded)
    }

    @Test
    fun `numbers that cannot be written exactly are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { CanonicalJson.encode(JsonObject(mapOf("n" to 1.5))) }
        assertThrows(IllegalArgumentException::class.java) {
            CanonicalJson.encode(JsonObject(mapOf("n" to 9_007_199_254_740_993L)))
        }
        assertEquals("""{"n":9007199254740992}""", encode("""{"n":9007199254740992}"""))
    }
}
