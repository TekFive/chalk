package org.tekfive.chalk.classification.pipeline

import java.util.UUID

/**
 * Receives each value a pattern finds inside a part, while the part is examined. Nothing an examination returns
 * holds text, so an application that needs the found text itself, for example to fingerprint it, takes it here.
 *
 * - A model's answer is not handed over. It can take in words around the value.
 * - A match of a field's name is not handed over. It says the whole value is the data type, and the application
 *   has the whole value.
 * - The cells of a table are not handed over. A long column is decided from a sample of its cells.
 * - A value two patterns find is handed over twice.
 *
 * The text handed over is as sensitive as the content. A receiver must not log it, and keeps it no longer than it
 * needs to.
 */
abstract class FoundValueReceiver {
    /** Called with the [text] a pattern matched as [dataTypeId] in the part at [path]. */
    abstract fun found(path: String, dataTypeId: UUID, text: String)
}
