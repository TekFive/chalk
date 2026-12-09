package org.tekfive.chalk.classification

import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType

/**
 * The broad kind of data a data type belongs to. An application that handles data by kind, such as "anything that
 * identifies a person", reads the category in place of listing every data type.
 *
 * An entry's id is stored in the database and never changes.
 */
enum class DataCategory(
    override val id: Int,
    override val displayName: String,
    val description: String,
) : DataEnum {
    CLASSIFICATION(
        0,
        "Data Classification",
        "Markings, banners, headers, or control designations that say how data is classified or must be handled.",
    ),
    DIRECT_IDENTITY(
        1,
        "Direct Identity",
        "Data that identifies a person by itself, such as a name, a government ID, or a biometric.",
    ),
    INDIRECT_IDENTITY(
        2,
        "Indirect Identity",
        "Data that can identify a person when combined with other data, such as a date, a postal code, a web " +
            "address, or a location.",
    ),
    DEMOGRAPHIC(
        3,
        "Demographic",
        "Attributes of a person or a population, such as age, gender, religion, or ethnicity.",
    ),
    CLINICAL(
        4,
        "Clinical",
        "Health conditions, diagnoses, treatments, lab results, medications, procedures, and other clinical data.",
    ),
    FINANCIAL(
        5,
        "Financial",
        "Account numbers, payment data, insurance IDs, billing codes, charges, balances, and other financial data.",
    ),
    LEGAL(
        6,
        "Legal",
        "Contracts, consent records, authorizations, legal notices, legal holds, and data about disputes.",
    ),
    SECRET(
        7,
        "Secret",
        "Material that grants access to a system, such as a password, an API key, a token, or a private key.",
    ),
    SECURITY(
        8,
        "Security",
        "Security findings, such as alerts, vulnerabilities, incident details, and access reviews.",
    ),
    OPERATIONAL(
        9,
        "Operational",
        "Staffing, scheduling, logistics, workflow status, and other data about how an organization runs.",
    ),
    TECHNICAL(
        10,
        "Technical",
        "Data about technical systems, such as source code, configuration, hardware details, and inventories.",
    ),
    TELEMETRY(
        11,
        "Telemetry",
        "Events, logs, traces, metrics, and sensor readings that machines produce.",
    ),
    INTELLECTUAL_PROPERTY(
        12,
        "Intellectual Property",
        "Proprietary material, such as algorithms, product designs, trade secrets, research, and business plans.",
    ),
    OTHER(99, "Other", "Data that fits none of the other categories."),
    ;

    companion object : DataEnumColumnType<DataCategory>()
}
