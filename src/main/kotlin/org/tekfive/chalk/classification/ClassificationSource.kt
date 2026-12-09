package org.tekfive.chalk.classification

import java.time.Instant

/** Who or what said that a data type or label applies. */
sealed class ClassificationSource {
    abstract val at: Instant

    /** A person decided it. [by] identifies that person in the host application. */
    data class Manual(val by: String, override val at: Instant) : ClassificationSource()

    /**
     * A classifier found it. [classifierVersion] identifies the exact classifier configuration that ran, [detector]
     * the part of it that matched, and [score] how sure it was, from 0 to 1.
     */
    data class Detected(
        val classifierVersion: String,
        val detector: String,
        val score: Double,
        override val at: Instant,
    ) : ClassificationSource()
}
