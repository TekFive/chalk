package org.tekfive.chalk.anonymization

/**
 * What a value must still be after it is anonymized, as the application's own schema says. A value is handed over
 * as text whatever its type, and the type says which replacements the place it goes back to can hold: a number
 * column cannot hold a placeholder.
 */
enum class ValueType {
    /** Any text. Every method can leave a value of this type. */
    TEXT,
    NUMBER,

    /** A calendar date. */
    DATE,

    /** A date with a time. */
    DATE_TIME,
    BOOLEAN,
}
