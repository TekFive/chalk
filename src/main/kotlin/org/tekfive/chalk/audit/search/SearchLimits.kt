package org.tekfive.chalk.audit.search

/** What one audit search works within, read from the settings when the search object is created. */
class SearchLimits(
    /** The most entries one call returns from each chain. A result that has more says where to continue. */
    val maxResults: Int,
    /** The most records one trace holds: the records searched for and every record linked to them. */
    val maxRecords: Int,
    /** How long after its event an entry may be stored before it is shown as late. */
    val lateSeconds: Int,
)
