package org.tekfive.chalk.audit.data

import org.tekfive.chalk.resource.ResourceRef
import java.util.UUID

/** A subject with its reference opened, such as a patient with their medical record number. */
class SubjectReference(
    val number: Long,
    /** What kind of thing the reference identifies. */
    val kindId: UUID,
    /** The system whose ID the reference is. */
    val system: ResourceRef,
    /** The data type the reference was brought in as. */
    val dataTypeId: UUID,
    val reference: String,
)
