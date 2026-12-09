package org.tekfive.chalk.audit

import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType

/** What an audit entry says happened. The set is closed because search is written against it. */
enum class EventType(
    override val id: Int,
    override val displayName: String,
) : DataEnum {
    CHANGED(0, "Changed"),
    ACCESSED(1, "Accessed"),
    DISCLOSED(2, "Disclosed"),
    ACQUIRED(3, "Acquired"),
    RELEASED(4, "Released"),
    DERIVED(5, "Derived"),
    SEARCHED(6, "Searched"),
    PRUNED(7, "Pruned"),
    CHECKPOINTED(8, "Checkpointed"),

    /** Data came into the system from a source. */
    ENTERED(9, "Entered"),

    /** A tracked value was replaced. The entry names the field and holds neither value. */
    VALUE_CHANGED(10, "Value changed"),

    /** A tracked value was taken out of its record. */
    VALUE_REMOVED(11, "Value removed"),
    LABEL_APPLIED(12, "Label applied"),
    LABEL_REMOVED(13, "Label removed"),

    /** Entries that could not be recorded while the stage was unreachable. The entry counts them. */
    GAP(14, "Gap"),

    /** Something happened that the application declared as an event kind. The entry names the kind. */
    OCCURRED(15, "Occurred"),

    /** A subject's stored reference, such as a medical record number, was opened. */
    REFERENCE_READ(16, "Reference read"),

    /** A value was put in a field of a record that had none there. The entry names the field and holds no value. */
    VALUE_ADDED(17, "Value added"),
    ;

    companion object : DataEnumColumnType<EventType>()
}

enum class AuditDecision(
    override val id: Int,
    override val displayName: String,
) : DataEnum {
    ALLOWED(0, "Allowed"),
    DENIED(1, "Denied"),
    ;

    companion object : DataEnumColumnType<AuditDecision>()
}
