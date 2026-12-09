package org.tekfive.chalk.audit

/**
 * Thrown when an entry cannot be held, so the operation it describes has no record. The operation must not go on
 * unless the caller decides it may.
 */
class AuditUnavailableException(message: String, cause: Throwable) : RuntimeException(message, cause)
