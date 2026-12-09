package org.tekfive.chalk.classification.recognizer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MarkingVocabularyTest {
    @Test
    fun `the categories and controls of a marking are read in the registry's own words`() {
        val tokens = MarkingVocabulary.read("SP-CTI/PRVCY//NF/REL TO USA, GBR")

        assertEquals(setOf("SP-CTI", "PRVCY"), tokens.categories)
        assertEquals(setOf("NOFORN", "REL TO"), tokens.controls)
    }

    @Test
    fun `words outside the registry are never returned`() {
        val tokens = MarkingVocabulary.read("PRVCY, see Pat Example at extension 0100 about the FEDCONTRACT")

        assertEquals(setOf("PRVCY"), tokens.categories)
        assertEquals(emptySet<String>(), tokens.controls)
    }
}
