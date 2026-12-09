package org.tekfive.chalk.audit.data

import org.tekfive.chalk.resource.ResourceType
import org.tekfive.chalk.resource.ResourceRef

/**
 * Says where, in data entering the system, the reference to each row's subject is found. The subject is whatever
 * the row is about, such as a patient, an order, or a device. The reference is its ID in the system the data came
 * from, such as a medical record number.
 *
 * The audit history keeps the reference encrypted, once for each subject, so a later report can say whose data
 * something happened to. Nothing else about the subject is kept.
 */
class SubjectDefinition(
    /** The path whose value is the reference. Its data type must be marked as usable for a subject reference. */
    val path: String,
    /** What kind of thing the reference identifies. */
    val kind: ResourceType,
    /** The system whose ID the reference is. The same reference from two systems names two subjects. */
    val system: ResourceRef,
    /** True to refuse data in which a row has no reference. False to bring such a row in with no subject. */
    val isRequired: Boolean,
)

/**
 * Thrown when rows have no subject reference and their entry point requires one. Nothing was brought in.
 * [missingRows] is how many rows had none.
 */
class SubjectMissingException(
    val missingRows: Int,
) : RuntimeException("$missingRows rows have no subject reference, and their entry point requires one.")
