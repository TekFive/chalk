package org.tekfive.chalk.classification.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AnswerShapeTest {
    @Test
    fun `a name is capitalized words with no digits, and not only a pronoun or a role`() {
        assertEquals(
            listOf("Maria Okafor", "Dr. Priya Raman", "Juan de la Cruz", "Black or African American"),
            believed(
                AnswerShape.NAME,
                "Maria Okafor", "Dr. Priya Raman", "Juan de la Cruz", "Black or African American",
                "She", "Patient", "Mother", "applicant", "34 year old male", "m.okafor", "BRCA1", "Verified identity",
            ),
        )
    }

    @Test
    fun `a place has a capitalized word and is not a single code`() {
        assertEquals(
            listOf("Tacoma", "4410 Larkspur Road, Fairview", "the UK"),
            believed(
                AnswerShape.PLACE,
                "Tacoma", "4410 Larkspur Road, Fairview", "the UK",
                "front desk", "room 415", "M54.5", "MR-7741902", "AWS_SECRET_ACCESS_KEY",
            ),
        )
    }

    @Test
    fun `a date is written in words or a usual numeric form, and is not a bare number or an age`() {
        assertEquals(
            listOf("last month", "March 3, 2027", "2019", "04/17/1959", "2027-01-15", "14:05"),
            believed(
                AnswerShape.DATE,
                "last month", "March 3, 2027", "2019", "04/17/1959", "2027-01-15", "14:05",
                "449871265", "536-90-4399", "0069-0151-01", "40021", "67-year-old", "age 54", "AWS_ACCESS_KEY_ID",
            ),
        )
    }

    @Test
    fun `words have none of the characters of a setting's name`() {
        assertEquals(listOf("stress test"), believed(AnswerShape.WORDS, "stress test", "api_key", "token=abc"))
        assertEquals(listOf("api_key", "536-90-4399"), believed(AnswerShape.ANY, "api_key", "536-90-4399"))
    }

    private fun believed(shape: AnswerShape, vararg texts: String): List<String> {
        return texts.filter { shape.accepts(it) }
    }
}
