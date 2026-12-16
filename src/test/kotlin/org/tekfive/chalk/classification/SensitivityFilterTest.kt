package org.tekfive.chalk.classification

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.tekfive.jfk.JsonArray
import org.tekfive.jfk.JsonMappingException
import org.tekfive.jfk.JsonObject
import org.tekfive.jfk.JsonString
import java.util.UUID

class SensitivityFilterTest {
    private val typeA = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val typeB = UUID.fromString("00000000-0000-0000-0000-000000000002")
    private val typeC = UUID.fromString("00000000-0000-0000-0000-000000000003")
    private val labelA = UUID.fromString("00000000-0000-0000-0000-000000000011")
    private val labelB = UUID.fromString("00000000-0000-0000-0000-000000000012")

    @Test
    fun `data types leaf evaluates ANY and ALL set match modes`() {
        val anyType = SensitivityFilter.anyDataType(typeA, typeB)
        val allTypes = SensitivityFilter.allDataTypes(typeA, typeB)

        assertFalse(anyType.matches(emptySet(), emptySet()))
        assertTrue(anyType.matches(setOf(typeA), emptySet()))
        assertTrue(anyType.matches(setOf(typeB, typeC), emptySet()))
        assertFalse(anyType.matches(setOf(typeC), emptySet()))

        assertFalse(allTypes.matches(setOf(typeA), emptySet()))
        assertTrue(allTypes.matches(setOf(typeA, typeB), emptySet()))
        assertTrue(allTypes.matches(setOf(typeA, typeB, typeC), emptySet()))
    }

    @Test
    fun `data labels leaf evaluates ANY and ALL set match modes`() {
        val anyLabel = SensitivityFilter.anyLabel(labelA, labelB)
        val allLabels = SensitivityFilter.allLabels(labelA, labelB)

        assertFalse(anyLabel.matches(emptySet(), emptySet()))
        assertTrue(anyLabel.matches(emptySet(), setOf(labelA)))
        assertFalse(allLabels.matches(emptySet(), setOf(labelA)))
        assertTrue(allLabels.matches(emptySet(), setOf(labelA, labelB)))
    }

    @Test
    fun `data categories leaf evaluates ANY and ALL against data type categories`() {
        val categories = mapOf(
            typeA to DataCategory.DIRECT_IDENTITY,
            typeB to DataCategory.CLINICAL,
            typeC to DataCategory.FINANCIAL,
        )
        val anyCategory = SensitivityFilter.anyCategory(DataCategory.DIRECT_IDENTITY, DataCategory.INDIRECT_IDENTITY)
        val allCategories = SensitivityFilter.allCategories(DataCategory.DIRECT_IDENTITY, DataCategory.CLINICAL)

        assertTrue(anyCategory.matches(setOf(typeA), emptySet(), categories))
        assertFalse(anyCategory.matches(setOf(typeB), emptySet(), categories))
        assertFalse(anyCategory.matches(setOf(typeA), emptySet(), emptyMap()))

        assertFalse(allCategories.matches(setOf(typeA), emptySet(), categories))
        assertTrue(allCategories.matches(setOf(typeA, typeB), emptySet(), categories))
        assertTrue(allCategories.matches(setOf(typeA, typeB, typeC), emptySet(), categories))
    }

    @Test
    fun `nested ANY and ALL groups evaluate and return exact matched leaves`() {
        val identityLeaf = SensitivityFilter.anyCategory(DataCategory.DIRECT_IDENTITY, DataCategory.INDIRECT_IDENTITY)
        val clinicalLeaf = SensitivityFilter.anyCategory(DataCategory.CLINICAL)
        val labelLeaf = SensitivityFilter.label(labelA)
        val hipaaFilter = SensitivityFilter.any(
            SensitivityFilter.all(identityLeaf, clinicalLeaf),
            labelLeaf,
        )
        val categories = mapOf(
            typeA to DataCategory.DIRECT_IDENTITY,
            typeB to DataCategory.CLINICAL,
        )

        assertFalse(hipaaFilter.matches(setOf(typeA), emptySet(), categories))
        assertEquals(emptyList<SensitivityFilter>(), hipaaFilter.matchedLeaves(setOf(typeA), emptySet(), categories))

        assertTrue(hipaaFilter.matches(setOf(typeA, typeB), emptySet(), categories))
        assertEquals(
            listOf(identityLeaf, clinicalLeaf),
            hipaaFilter.matchedLeaves(setOf(typeA, typeB), emptySet(), categories),
        )

        assertTrue(hipaaFilter.matches(setOf(typeA, typeB), setOf(labelA), categories))
        assertEquals(
            listOf(identityLeaf, clinicalLeaf, labelLeaf),
            hipaaFilter.matchedLeaves(setOf(typeA, typeB), setOf(labelA), categories),
        )

        assertEquals(emptySet<UUID>(), hipaaFilter.referencedDataTypeIds())
        assertEquals(setOf(labelA), hipaaFilter.referencedLabelIds())
        assertEquals(
            setOf(DataCategory.DIRECT_IDENTITY, DataCategory.INDIRECT_IDENTITY, DataCategory.CLINICAL),
            hipaaFilter.referencedCategories(),
        )
    }

    @Test
    fun `json round-trip is exact and canonical regardless of set insertion order`() {
        val first = SensitivityFilter.any(
            SensitivityFilter.all(
                SensitivityFilter.allDataTypes(typeB, typeA),
                SensitivityFilter.anyLabel(labelB, labelA),
            ),
            SensitivityFilter.allCategories(DataCategory.FINANCIAL, DataCategory.CLINICAL),
        )
        val second = SensitivityFilter.any(
            SensitivityFilter.all(
                SensitivityFilter.allDataTypes(typeA, typeB),
                SensitivityFilter.anyLabel(labelA, labelB),
            ),
            SensitivityFilter.allCategories(DataCategory.CLINICAL, DataCategory.FINANCIAL),
        )

        val firstJson = first.toJsonObject()
        val secondJson = second.toJsonObject()
        assertEquals(firstJson.toJsonString(), secondJson.toJsonString())
        assertEquals(first, SensitivityFilter.fromJson(firstJson))
        assertEquals(setOf(typeA, typeB), first.referencedDataTypeIds())
        assertEquals(setOf(labelA, labelB), first.referencedLabelIds())
        assertEquals(setOf(DataCategory.CLINICAL, DataCategory.FINANCIAL), first.referencedCategories())
    }

    @Test
    fun `validation rejects empty groups, empty leaves, and nesting beyond max depth`() {
        assertThrows(IllegalArgumentException::class.java) {
            SensitivityFilter.Group(FilterLogic.ALL, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SensitivityFilter.DataTypes(emptySet())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SensitivityFilter.DataLabels(emptySet())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SensitivityFilter.DataCategories(emptySet())
        }

        val depth4 = SensitivityFilter.all(
            SensitivityFilter.any(
                SensitivityFilter.all(
                    SensitivityFilter.any(SensitivityFilter.dataType(typeA)),
                ),
            ),
        )
        assertEquals(depth4, SensitivityFilter.fromJson(depth4.toJsonObject()))

        assertThrows(IllegalArgumentException::class.java) {
            SensitivityFilter.all(depth4)
        }

        val depth5Json = JsonObject(
            mapOf(
                "kind" to JsonString("group"),
                "logic" to JsonString("ALL"),
                "children" to JsonArray(listOf(depth4.toJsonObject())),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            SensitivityFilter.fromJson(depth5Json)
        }

        val unknownKind = JsonObject(mapOf("kind" to JsonString("not")))
        assertThrows(JsonMappingException::class.java) {
            SensitivityFilter.fromJson(unknownKind)
        }
    }
}
