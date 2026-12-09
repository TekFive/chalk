package org.tekfive.chalk.classification.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ModelWorkerProtocolTest {
    private val units = listOf(ModelUnit(0, "Ada 😀 Lovelace"), ModelUnit(1, "secret text"))

    private fun answer(body: String): String {
        return """{"version":1,"requestId":"r1",$body}"""
    }

    @Test
    fun `positions after a character outside the basic plane move by one`() {
        val line = answer(
            """"results":[{"unitId":0,"start":0,"end":3,"label":"PERSON","score":0.9},""" +
                """{"unitId":0,"start":6,"end":14,"label":"PERSON","score":0.5}],""" +
                """"failedUnits":[{"unitId":1,"error":"ValueError"}]""",
        )

        val parsed = ModelWorkerProtocol.parseAnswer(line, "r1", units)

        assertEquals(listOf(0 to 3, 7 to 15), parsed.matches.map { it.start to it.end })
        assertEquals("Lovelace", units[0].text.substring(parsed.matches[1].start, parsed.matches[1].end))
        assertEquals(mapOf(1 to "ValueError"), parsed.failedUnits)
    }

    @Test
    fun `an answer that does not fit the request is a violation`() {
        val results = { result: String -> answer(""""results":[$result],"failedUnits":[]""") }
        val lines = listOf(
            "not json",
            "[1]",
            """{"version":2,"requestId":"r1","results":[],"failedUnits":[]}""",
            """{"version":1,"requestId":"other","results":[],"failedUnits":[]}""",
            answer(""""results":[]"""),
            results("""{"unitId":7,"start":0,"end":3,"label":"PERSON","score":0.9}"""),
            results("""{"unitId":1,"start":0,"end":99,"label":"PERSON","score":0.9}"""),
            results("""{"unitId":1,"start":5,"end":5,"label":"PERSON","score":0.9}"""),
            results("""{"unitId":1,"start":0,"end":3,"label":"PERSON","score":1.5}"""),
            results("""{"unitId":1,"start":0,"end":3,"score":0.9}"""),
        )

        for (line in lines) {
            val parse: () -> Unit = { ModelWorkerProtocol.parseAnswer(line, "r1", units) }
            assertThrows(ModelWorkerProtocol.Violation::class.java, parse, line)
        }
    }

    @Test
    fun `a worker's own words never reach a failure message`() {
        val declined = assertThrows(ModelWorkerProtocol.Rejected::class.java) {
            ModelWorkerProtocol.parseAnswer(answer(""""error":"the patient said secret text""""), "r1", units)
        }
        val failed = ModelWorkerProtocol.parseAnswer(
            answer(""""results":[],"failedUnits":[{"unitId":1,"error":"secret text"}]"""),
            "r1",
            units,
        )
        val unparsed = assertThrows(ModelWorkerProtocol.Violation::class.java) {
            ModelWorkerProtocol.parseAnswer("secret text", "r1", units)
        }

        assertEquals("The model worker declined the request: error.", declined.message)
        assertEquals(mapOf(1 to "error"), failed.failedUnits)
        assertFalse(unparsed.message.orEmpty().contains("secret"))
    }

    @Test
    fun `a worker is ready only when it names the manifest it loaded`() {
        val digest = "ab".repeat(32)

        val ready = """{"version":1,"ready":true,"manifestDigest":"$digest"}"""
        assertEquals(digest, ModelWorkerProtocol.readyManifestDigest(ready))
        val lines = listOf(
            """{"version":1,"ready":true}""",
            """{"version":1,"ready":false,"errorCode":"INITIALIZATION_FAILED"}""",
            """{"version":2,"ready":true,"manifestDigest":"$digest"}""",
            "Loading model...",
        )
        for (line in lines) {
            val read: () -> Unit = { ModelWorkerProtocol.readyManifestDigest(line) }
            assertThrows(ModelWorkerProtocol.Violation::class.java, read, line)
        }
    }
}
