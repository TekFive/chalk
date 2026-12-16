package org.tekfive.chalk.resource

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.db.db
import java.util.UUID
import kotlin.reflect.KProperty1

/**
 * A table whose rows can be created, updated, or deleted only by naming who is doing it. Each change is handed to
 * [record] inside the transaction that makes it, so a change and its record succeed or fail together. A subclass
 * decides where the record goes.
 *
 * Statements written directly against the table, and rows removed by a database cascade, bypass this class and
 * are not recorded.
 */
abstract class RecordedTable<D : UuidData>(
    name: String,
    val resourceType: ResourceType,
) : UuidDataTable<D>(name) {
    /** Properties whose values are never kept in a record. A change to one is recorded by name only. */
    protected open val secretProperties: Set<KProperty1<D, *>>
        get() = emptySet()

    private val secretNames: Set<String> by lazy { secretProperties.map { it.name }.toSet() }

    /**
     * Keeps the record of one change. Called once for each change, inside that change's transaction. It must
     * throw when the record cannot be kept, so the change is rolled back and never stands unrecorded.
     */
    protected abstract fun record(change: RecordedChange)

    /**
     * The policy version a change to this table produces, for a table whose rows decide how data is handled.
     * Called once for each recorded change, inside that change's transaction. Null for every other table.
     */
    protected open fun policyVersionAfterChange(): Long? {
        return null
    }

    /**
     * The ID a row's history is kept under. Override it for a row that stands for something with an identity of
     * its own, so a row that is removed and created again continues one history.
     */
    protected open fun resourceId(data: D): String {
        return data.id.toString()
    }

    /**
     * [related] holds values that belong to the row but are stored outside it, such as the rows of a join table.
     * They are recorded with the row's own values.
     */
    open fun create(data: D, actor: ResourceRef, related: Map<String, Any?> = emptyMap()): D {
        return db {
            val created = super.create(data)
            val after = ChangeValues.with(ChangeValues.of(created, secretNames), related)
            val payload = ChangeValues.payload(before = null, after = after, emptyList())
            recordChange(RecordedChange.CREATE, actor, created, payload)
            created
        }
    }

    /**
     * Records the difference between the stored row and the row after the update. An update that changes nothing
     * is not recorded.
     */
    open fun update(data: D, actor: ResourceRef): D {
        check(data.linkedToDb) { "Cannot update: data has no id" }
        return db {
            val redacted = data.dirtyProperties.filter { it in secretNames }
            val before = ChangeValues.of(lockStored(data.id), secretNames)
            val updated = super.update(data)
            val after = ChangeValues.of(lockStored(data.id), secretNames)

            val payload = ChangeValues.changed(before, after, redacted)
            if (payload != null) {
                recordChange(RecordedChange.UPDATE, actor, updated, payload)
            }
            updated
        }
    }

    fun save(data: D, actor: ResourceRef): D {
        if (data.linkedToDb) {
            return update(data, actor)
        }
        return create(data, actor)
    }

    /** [related] holds the values stored outside the row that are removed with it. */
    open fun delete(data: D, actor: ResourceRef, related: Map<String, Any?> = emptyMap()) {
        check(data.linkedToDb) { "Cannot delete: data has no id" }
        db {
            val stored = lockStored(data.id)
            val before = ChangeValues.with(ChangeValues.of(stored, secretNames), related)
            super.delete(data)
            val payload = ChangeValues.payload(before = before, after = null, emptyList())
            recordChange(RecordedChange.DELETE, actor, stored, payload)
        }
    }

    private fun recordChange(action: String, actor: ResourceRef, data: D, payload: JsonObject) {
        record(RecordedChange(action, actor, resourceOf(data), payload, policyVersionAfterChange()))
    }

    /** The resource a row's history is kept under, for reading that history back. */
    fun resourceOf(data: D): ResourceRef {
        return resourceType.ref(resourceId(data))
    }

    /** The values of [data] as a record of a change holds them: every property except the secret ones. */
    fun recordedValues(data: D): JsonObject {
        return ChangeValues.of(data, secretNames)
    }

    // Reads the row from the database, not the cache, and locks it so the recorded values are the ones changed.
    private fun lockStored(dataId: UUID): D {
        val row = selectAll().where { id eq dataId }.forUpdate(ForUpdateOption.ForUpdate).singleOrNull()
        checkNotNull(row) { "Cannot change $tableName $dataId: no such row." }
        return map(row)
    }

    @Deprecated("Name the actor: create(data, actor).", level = DeprecationLevel.ERROR)
    override fun create(data: D): D {
        throw UnsupportedOperationException(UNRECORDED)
    }

    @Deprecated("Name the actor: create(data, actor).", level = DeprecationLevel.ERROR)
    override fun create(data: D, id: UUID): D {
        throw UnsupportedOperationException(UNRECORDED)
    }

    @Deprecated("Name the actor: update(data, actor).", level = DeprecationLevel.ERROR)
    override fun update(data: D): D {
        throw UnsupportedOperationException(UNRECORDED)
    }

    @Deprecated("Name the actor: update(data, actor).", level = DeprecationLevel.ERROR)
    override fun update(data: D, column: Column<*>, vararg additionalColumns: Column<*>): D {
        throw UnsupportedOperationException(UNRECORDED)
    }

    @Deprecated("Name the actor: save(data, actor).", level = DeprecationLevel.ERROR)
    override fun save(data: D): D {
        throw UnsupportedOperationException(UNRECORDED)
    }

    @Deprecated("Name the actor: delete(data, actor).", level = DeprecationLevel.ERROR)
    override fun delete(data: D) {
        throw UnsupportedOperationException(UNRECORDED)
    }

    @Deprecated("Delete each row with delete(data, actor).", level = DeprecationLevel.ERROR)
    override fun <T> deleteByColumnValue(value: T, column: Column<T>): Int {
        throw UnsupportedOperationException(UNRECORDED)
    }

    private companion object {
        const val UNRECORDED = "A recorded table cannot be changed without naming the actor."
    }
}
