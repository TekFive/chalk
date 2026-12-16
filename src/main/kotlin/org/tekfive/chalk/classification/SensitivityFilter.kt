package org.tekfive.chalk.classification

import org.tekfive.jfk.FromJsonObject
import org.tekfive.jfk.JsonArray
import org.tekfive.jfk.JsonMappingException
import org.tekfive.jfk.JsonObject
import org.tekfive.jfk.JsonString
import org.tekfive.jfk.JsonValue
import org.tekfive.jfk.ToJsonObject
import java.util.UUID
import kotlin.reflect.KProperty

/** How a [SensitivityFilter.Group] combines its children. */
enum class FilterLogic {
    /** Every child filter must match. */
    ALL,

    /** At least one child filter must match. */
    ANY,
}

/** How a leaf filter matches against the items present on a piece of data. */
enum class SetMatch {
    /** At least one listed item must be present. */
    ANY,

    /** Every listed item must be present. */
    ALL,
}

/**
 * A monotonic expression that decides whether a piece of data matches a [SensitivityLevel].
 *
 * Filters only add conditions (conjunction and disjunction) and never negate them, so adding a data type or label
 * to a piece of data can never lower its sensitivity level.
 */
sealed class SensitivityFilter : ToJsonObject {
    /** Combines one or more child filters with [FilterLogic.ALL] or [FilterLogic.ANY]. */
    data class Group(
        val logic: FilterLogic,
        val children: List<SensitivityFilter>,
    ) : SensitivityFilter() {
        init {
            require(children.isNotEmpty()) { "A filter group needs at least one child." }
            require(nestingDepth() <= MAX_DEPTH) {
                "A sensitivity filter cannot nest more than $MAX_DEPTH groups deep."
            }
        }
    }

    /** Matches when the data carries [SetMatch.ANY] or [SetMatch.ALL] of [dataTypeIds]. */
    data class DataTypes(
        val dataTypeIds: Set<UUID>,
        val match: SetMatch = SetMatch.ANY,
    ) : SensitivityFilter() {
        init {
            require(dataTypeIds.isNotEmpty()) { "A data types filter needs at least one data type." }
        }
    }

    /** Matches when the data carries [SetMatch.ANY] or [SetMatch.ALL] of [labelIds]. */
    data class DataLabels(
        val labelIds: Set<UUID>,
        val match: SetMatch = SetMatch.ANY,
    ) : SensitivityFilter() {
        init {
            require(labelIds.isNotEmpty()) { "A data labels filter needs at least one label." }
        }
    }

    /** Matches when the data carries data types in [SetMatch.ANY] or [SetMatch.ALL] of [categories]. */
    data class DataCategories(
        val categories: Set<DataCategory>,
        val match: SetMatch = SetMatch.ANY,
    ) : SensitivityFilter() {
        init {
            require(categories.isNotEmpty()) { "A data categories filter needs at least one category." }
        }
    }

    /** Every [DataType] ID referenced anywhere in this filter. */
    fun referencedDataTypeIds(): Set<UUID> {
        val ids = mutableSetOf<UUID>()
        collectDataTypeIds(ids)
        return ids
    }

    /** Every [DataLabel] ID referenced anywhere in this filter. */
    fun referencedLabelIds(): Set<UUID> {
        val ids = mutableSetOf<UUID>()
        collectLabelIds(ids)
        return ids
    }

    /** Every [DataCategory] referenced anywhere in this filter. */
    fun referencedCategories(): Set<DataCategory> {
        val categories = mutableSetOf<DataCategory>()
        collectCategories(categories)
        return categories
    }

    /** Whether data carrying [dataTypeIds] and [labelIds] satisfies this filter. */
    fun matches(
        dataTypeIds: Set<UUID>,
        labelIds: Set<UUID>,
        dataTypeCategories: Map<UUID, DataCategory> = emptyMap(),
    ): Boolean {
        val presentCategories = presentCategories(dataTypeIds, dataTypeCategories)
        return matchesResolved(dataTypeIds, labelIds, presentCategories)
    }

    /**
     * Returns the leaf filters that caused this filter to match, or an empty list if this filter did not match.
     *
     * A matching [Group] with [FilterLogic.ALL] returns the matched leaves of all its children. A matching [Group]
     * with [FilterLogic.ANY] returns the matched leaves of every child that matched. A matching leaf returns
     * itself.
     */
    fun matchedLeaves(
        dataTypeIds: Set<UUID>,
        labelIds: Set<UUID>,
        dataTypeCategories: Map<UUID, DataCategory> = emptyMap(),
    ): List<SensitivityFilter> {
        val presentCategories = presentCategories(dataTypeIds, dataTypeCategories)
        return matchedLeavesResolved(dataTypeIds, labelIds, presentCategories)
    }

    override fun toJsonObject(): JsonObject {
        val fields = LinkedHashMap<String, JsonValue>()
        when (this) {
            is Group -> {
                fields[FIELD_KIND] = JsonString(KIND_GROUP)
                fields[FIELD_LOGIC] = JsonString(logic.name)
                fields[FIELD_CHILDREN] = JsonArray(children.map { it.toJsonObject() })
            }
            is DataTypes -> {
                fields[FIELD_KIND] = JsonString(KIND_DATA_TYPES)
                fields[FIELD_MATCH] = JsonString(match.name)
                fields[FIELD_DATA_TYPE_IDS] = JsonArray(dataTypeIds.map { it.toString() }.sorted())
            }
            is DataLabels -> {
                fields[FIELD_KIND] = JsonString(KIND_DATA_LABELS)
                fields[FIELD_MATCH] = JsonString(match.name)
                fields[FIELD_LABEL_IDS] = JsonArray(labelIds.map { it.toString() }.sorted())
            }
            is DataCategories -> {
                fields[FIELD_KIND] = JsonString(KIND_DATA_CATEGORIES)
                fields[FIELD_MATCH] = JsonString(match.name)
                fields[FIELD_CATEGORIES] = JsonArray(categories.map { it.name }.sorted())
            }
        }
        return JsonObject(fields)
    }

    internal fun nestingDepth(): Int {
        return when (this) {
            is Group -> {
                var deepest = 0
                for (child in children) {
                    val depth = child.nestingDepth()
                    if (depth > deepest) {
                        deepest = depth
                    }
                }
                deepest + 1
            }
            is DataTypes,
            is DataLabels,
            is DataCategories,
            -> 0
        }
    }

    private fun collectDataTypeIds(target: MutableSet<UUID>) {
        when (this) {
            is Group -> {
                for (child in children) {
                    child.collectDataTypeIds(target)
                }
            }
            is DataTypes -> target.addAll(dataTypeIds)
            is DataLabels,
            is DataCategories,
            -> {}
        }
    }

    private fun collectLabelIds(target: MutableSet<UUID>) {
        when (this) {
            is Group -> {
                for (child in children) {
                    child.collectLabelIds(target)
                }
            }
            is DataLabels -> target.addAll(labelIds)
            is DataTypes,
            is DataCategories,
            -> {}
        }
    }

    private fun collectCategories(target: MutableSet<DataCategory>) {
        when (this) {
            is Group -> {
                for (child in children) {
                    child.collectCategories(target)
                }
            }
            is DataCategories -> target.addAll(categories)
            is DataTypes,
            is DataLabels,
            -> {}
        }
    }

    private fun matchesResolved(
        presentDataTypeIds: Set<UUID>,
        presentLabelIds: Set<UUID>,
        presentCategories: Set<DataCategory>,
    ): Boolean {
        return when (this) {
            is Group -> when (logic) {
                FilterLogic.ALL -> {
                    for (child in children) {
                        if (!child.matchesResolved(presentDataTypeIds, presentLabelIds, presentCategories)) {
                            return false
                        }
                    }
                    true
                }
                FilterLogic.ANY -> {
                    for (child in children) {
                        if (child.matchesResolved(presentDataTypeIds, presentLabelIds, presentCategories)) {
                            return true
                        }
                    }
                    false
                }
            }
            is DataTypes -> matchesSet(dataTypeIds, presentDataTypeIds, match)
            is DataLabels -> matchesSet(labelIds, presentLabelIds, match)
            is DataCategories -> matchesSet(categories, presentCategories, match)
        }
    }

    private fun matchedLeavesResolved(
        presentDataTypeIds: Set<UUID>,
        presentLabelIds: Set<UUID>,
        presentCategories: Set<DataCategory>,
    ): List<SensitivityFilter> {
        return when (this) {
            is Group -> when (logic) {
                FilterLogic.ALL -> {
                    val leaves = mutableListOf<SensitivityFilter>()
                    for (child in children) {
                        val childLeaves = child.matchedLeavesResolved(
                            presentDataTypeIds,
                            presentLabelIds,
                            presentCategories,
                        )
                        if (childLeaves.isEmpty()) {
                            return emptyList()
                        }
                        leaves.addAll(childLeaves)
                    }
                    leaves
                }
                FilterLogic.ANY -> {
                    val leaves = mutableListOf<SensitivityFilter>()
                    for (child in children) {
                        val childLeaves = child.matchedLeavesResolved(
                            presentDataTypeIds,
                            presentLabelIds,
                            presentCategories,
                        )
                        leaves.addAll(childLeaves)
                    }
                    leaves
                }
            }
            is DataTypes -> if (matchesSet(dataTypeIds, presentDataTypeIds, match)) {
                listOf(this)
            } else {
                emptyList()
            }
            is DataLabels -> if (matchesSet(labelIds, presentLabelIds, match)) {
                listOf(this)
            } else {
                emptyList()
            }
            is DataCategories -> if (matchesSet(categories, presentCategories, match)) {
                listOf(this)
            } else {
                emptyList()
            }
        }
    }

    companion object : FromJsonObject<SensitivityFilter> {
        /** Maximum number of nested [Group] nodes allowed in a filter. */
        const val MAX_DEPTH = 4

        private const val FIELD_KIND = "kind"
        private const val FIELD_LOGIC = "logic"
        private const val FIELD_CHILDREN = "children"
        private const val FIELD_MATCH = "match"
        private const val FIELD_DATA_TYPE_IDS = "dataTypeIds"
        private const val FIELD_LABEL_IDS = "labelIds"
        private const val FIELD_CATEGORIES = "categories"

        private const val KIND_GROUP = "group"
        private const val KIND_DATA_TYPES = "dataTypes"
        private const val KIND_DATA_LABELS = "dataLabels"
        private const val KIND_DATA_CATEGORIES = "dataCategories"

        fun all(vararg children: SensitivityFilter): Group {
            return Group(FilterLogic.ALL, children.toList())
        }

        fun all(children: List<SensitivityFilter>): Group {
            return Group(FilterLogic.ALL, children)
        }

        fun any(vararg children: SensitivityFilter): Group {
            return Group(FilterLogic.ANY, children.toList())
        }

        fun any(children: List<SensitivityFilter>): Group {
            return Group(FilterLogic.ANY, children)
        }

        fun dataType(id: UUID): DataTypes {
            return DataTypes(setOf(id), SetMatch.ANY)
        }

        fun anyDataType(vararg ids: UUID): DataTypes {
            return DataTypes(ids.toSet(), SetMatch.ANY)
        }

        fun anyDataType(ids: Collection<UUID>): DataTypes {
            return DataTypes(ids.toSet(), SetMatch.ANY)
        }

        fun allDataTypes(vararg ids: UUID): DataTypes {
            return DataTypes(ids.toSet(), SetMatch.ALL)
        }

        fun allDataTypes(ids: Collection<UUID>): DataTypes {
            return DataTypes(ids.toSet(), SetMatch.ALL)
        }

        fun label(id: UUID): DataLabels {
            return DataLabels(setOf(id), SetMatch.ANY)
        }

        fun anyLabel(vararg ids: UUID): DataLabels {
            return DataLabels(ids.toSet(), SetMatch.ANY)
        }

        fun anyLabel(ids: Collection<UUID>): DataLabels {
            return DataLabels(ids.toSet(), SetMatch.ANY)
        }

        fun allLabels(vararg ids: UUID): DataLabels {
            return DataLabels(ids.toSet(), SetMatch.ALL)
        }

        fun allLabels(ids: Collection<UUID>): DataLabels {
            return DataLabels(ids.toSet(), SetMatch.ALL)
        }

        fun category(category: DataCategory): DataCategories {
            return DataCategories(setOf(category), SetMatch.ANY)
        }

        fun anyCategory(vararg categories: DataCategory): DataCategories {
            return DataCategories(categories.toSet(), SetMatch.ANY)
        }

        fun anyCategory(categories: Collection<DataCategory>): DataCategories {
            return DataCategories(categories.toSet(), SetMatch.ANY)
        }

        fun allCategories(vararg categories: DataCategory): DataCategories {
            return DataCategories(categories.toSet(), SetMatch.ALL)
        }

        fun allCategories(categories: Collection<DataCategory>): DataCategories {
            return DataCategories(categories.toSet(), SetMatch.ALL)
        }

        override fun fromJson(json: JsonObject): SensitivityFilter {
            return parse(json, path = "", groupDepth = 0)
        }

        override fun fromJson(
            json: JsonObject,
            treatEmptyStringAsNull: Boolean,
            vararg overrides: Pair<KProperty<*>, Any?>,
        ): SensitivityFilter {
            return fromJson(json)
        }

        private fun parse(json: JsonObject, path: String, groupDepth: Int): SensitivityFilter {
            val kindValue = json[FIELD_KIND]
            val kind = kindValue.string ?:
                throw JsonMappingException(joinPath(path, FIELD_KIND), "String", kindValue)

            return when (kind) {
                KIND_GROUP -> parseGroup(json, path, groupDepth)
                KIND_DATA_TYPES -> parseDataTypes(json, path)
                KIND_DATA_LABELS -> parseDataLabels(json, path)
                KIND_DATA_CATEGORIES -> parseDataCategories(json, path)
                else -> throw JsonMappingException(
                    joinPath(path, FIELD_KIND),
                    "one of [$KIND_GROUP, $KIND_DATA_TYPES, $KIND_DATA_LABELS, $KIND_DATA_CATEGORIES]",
                    kindValue,
                )
            }
        }

        private fun parseGroup(json: JsonObject, path: String, groupDepth: Int): Group {
            val nextDepth = groupDepth + 1
            require(nextDepth <= MAX_DEPTH) {
                "A sensitivity filter cannot nest more than $MAX_DEPTH groups deep."
            }

            val logicPath = joinPath(path, FIELD_LOGIC)
            val logicValue = json[FIELD_LOGIC]
            val logicName = logicValue.string ?:
                throw JsonMappingException(logicPath, "FilterLogic", logicValue)
            val logic = FilterLogic.entries.firstOrNull { it.name == logicName } ?:
                throw JsonMappingException(logicPath, "FilterLogic", logicValue)

            val childrenPath = joinPath(path, FIELD_CHILDREN)
            val childrenValue = json[FIELD_CHILDREN]
            val childrenArray = childrenValue as? JsonArray ?:
                throw JsonMappingException(childrenPath, "JsonArray", childrenValue)

            val children = mutableListOf<SensitivityFilter>()
            for ((index, item) in childrenArray.items.withIndex()) {
                val itemPath = "$childrenPath[$index]"
                val childObj = item as? JsonObject ?:
                    throw JsonMappingException(itemPath, "JsonObject", item)
                children.add(parse(childObj, itemPath, nextDepth))
            }
            return Group(logic, children)
        }

        private fun parseDataTypes(json: JsonObject, path: String): DataTypes {
            val match = parseSetMatch(json, path)
            val ids = parseUuidSet(json, FIELD_DATA_TYPE_IDS, path)
            return DataTypes(ids, match)
        }

        private fun parseDataLabels(json: JsonObject, path: String): DataLabels {
            val match = parseSetMatch(json, path)
            val ids = parseUuidSet(json, FIELD_LABEL_IDS, path)
            return DataLabels(ids, match)
        }

        private fun parseDataCategories(json: JsonObject, path: String): DataCategories {
            val match = parseSetMatch(json, path)
            val fieldPath = joinPath(path, FIELD_CATEGORIES)
            val value = json[FIELD_CATEGORIES]
            val array = value as? JsonArray ?:
                throw JsonMappingException(fieldPath, "JsonArray", value)

            val categories = mutableSetOf<DataCategory>()
            for ((index, item) in array.items.withIndex()) {
                val itemPath = "$fieldPath[$index]"
                val name = item.string ?:
                    throw JsonMappingException(itemPath, "DataCategory", item)
                val category = DataCategory.entries.firstOrNull { it.name == name } ?:
                    throw JsonMappingException(itemPath, "DataCategory", item)
                categories.add(category)
            }
            return DataCategories(categories, match)
        }

        private fun parseSetMatch(json: JsonObject, path: String): SetMatch {
            val matchValue = json[FIELD_MATCH]
            if (matchValue.isNull) {
                return SetMatch.ANY
            }
            val matchPath = joinPath(path, FIELD_MATCH)
            val name = matchValue.string ?:
                throw JsonMappingException(matchPath, "SetMatch", matchValue)
            return SetMatch.entries.firstOrNull { it.name == name } ?:
                throw JsonMappingException(matchPath, "SetMatch", matchValue)
        }

        private fun parseUuidSet(json: JsonObject, field: String, path: String): Set<UUID> {
            val fieldPath = joinPath(path, field)
            val value = json[field]
            val array = value as? JsonArray ?:
                throw JsonMappingException(fieldPath, "JsonArray", value)

            val ids = mutableSetOf<UUID>()
            for ((index, item) in array.items.withIndex()) {
                val itemPath = "$fieldPath[$index]"
                val raw = item.string ?:
                    throw JsonMappingException(itemPath, "UUID", item)
                val parsed = try {
                    UUID.fromString(raw)
                } catch (_: IllegalArgumentException) {
                    throw JsonMappingException(itemPath, "UUID", item)
                }
                ids.add(parsed)
            }
            return ids
        }

        private fun joinPath(prefix: String, field: String): String {
            if (prefix.isEmpty()) {
                return field
            }
            return "$prefix.$field"
        }

        private fun presentCategories(
            dataTypeIds: Set<UUID>,
            dataTypeCategories: Map<UUID, DataCategory>,
        ): Set<DataCategory> {
            if (dataTypeIds.isEmpty() || dataTypeCategories.isEmpty()) {
                return emptySet()
            }
            val categories = mutableSetOf<DataCategory>()
            for (id in dataTypeIds) {
                val category = dataTypeCategories[id]
                if (category != null) {
                    categories.add(category)
                }
            }
            return categories
        }

        private fun <T> matchesSet(required: Set<T>, present: Set<T>, match: SetMatch): Boolean {
            return when (match) {
                SetMatch.ANY -> {
                    for (item in required) {
                        if (item in present) {
                            return true
                        }
                    }
                    false
                }
                SetMatch.ALL -> present.containsAll(required)
            }
        }
    }
}
