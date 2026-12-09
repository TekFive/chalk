package org.tekfive.chalk.audit.data

import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataType
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** What bringing a record in found out about the subject of each of its rows. */
internal class AssignedSubjects(
    /** The subject number of every row in order, with null for a row that has no subject. */
    val numbers: List<Long?>,
    /** A hash over the fingerprint of every row's subject, in row order. */
    val digest: String,
) {
    val rowsWithout: Int
        get() = numbers.count { it == null }
}

/** Finds the subject of each row of data being brought in, and stores what is kept about subjects. */
internal class SubjectTracking(
    private val fingerprinter: Fingerprinter,
    private val cipher: ReferenceCipher,
) {
    /**
     * Works out the subject of every row from the values at the definition's path, adding subjects not seen
     * before. A row whose reference is missing, blank, or has no standard form has no subject.
     *
     * @throws IllegalArgumentException when the path has no data type marked as usable for a subject reference,
     * or no values were given for it.
     * @throws SubjectMissingException when a row has no subject and the definition requires one.
     */
    fun resolve(
        definition: SubjectDefinition,
        classified: ClassifiedData,
        values: Map<String, List<String?>>,
        at: Instant,
    ): AssignedSubjects {
        val dataType = referenceType(definition, classified)
        val given = requireNotNull(values[definition.path]) { "The subject reference path needs a value for each row." }

        val references = mutableListOf<RowReference?>()
        for (value in given) {
            references.add(reference(dataType, value))
        }
        val missing = references.count { it == null }
        if (missing > 0 && definition.isRequired) {
            throw SubjectMissingException(missing)
        }

        val entries = SubjectDictionary.resolve(definition, dataType.id, references.filterNotNull(), cipher, at)
        val numbers = mutableListOf<Long?>()
        val fingerprints = mutableListOf<Fingerprint?>()
        for (reference in references) {
            val entry = if (reference == null) {
                null
            } else {
                entries.getValue(reference.primary.key)
            }
            numbers.add(entry?.number)
            fingerprints.add(entry?.fingerprint)
        }
        return AssignedSubjects(numbers, digest(fingerprints))
    }

    /**
     * Stores the searchable values of the rows that have a subject, each once for its subject. [rows] and
     * [numbers] give the value and the subject number of every row in order.
     */
    fun addValues(dataType: DataType, rows: List<String?>, numbers: List<Long?>, at: Instant) {
        val values = mutableListOf<SubjectValue>()
        for ((row, value) in rows.withIndex()) {
            val number = numbers[row]
            if (value == null || number == null) {
                continue
            }
            val candidates = fingerprinter.candidates(dataType, value)
            if (candidates.isNotEmpty()) {
                values.add(SubjectValue(number, candidates, fingerprinter.primaryVersion))
            }
        }
        if (values.isNotEmpty()) {
            SubjectValues.addMissing(dataType.id, values, at)
        }
    }

    private fun referenceType(definition: SubjectDefinition, classified: ClassifiedData): DataType {
        val stated = DataType.findByIds(classified.dataTypeIdsAt(definition.path).toList())
        val usable = stated.filter { it.subjectReference }
        require(usable.size == 1) {
            "The subject reference path needs exactly one data type marked as usable for a subject reference."
        }
        return usable.single()
    }

    private fun reference(dataType: DataType, value: String?): RowReference? {
        if (value.isNullOrBlank()) {
            return null
        }
        val candidates = fingerprinter.candidates(dataType, value)
        if (candidates.isEmpty()) {
            return null
        }
        return RowReference(value, candidates, fingerprinter.primaryVersion)
    }

    companion object {
        private const val NONE: Byte = 0
        private const val PRESENT: Byte = 1

        /**
         * The digest of the subjects [recordId] points at now, or null when the record has none. It equals the
         * digest in the record's entry for as long as no row has been pointed at another subject.
         */
        fun digestOf(recordId: UUID): String? {
            val numbers = RecordSubjects.find(recordId) ?:
                return null

            val known = SubjectDictionary.findFingerprints(numbers.filterNotNull())
            val fingerprints = mutableListOf<Fingerprint?>()
            for (number in numbers) {
                fingerprints.add(known[number])
            }
            return digest(fingerprints)
        }

        // Covers the fingerprint of every row's subject in row order, so pointing a row at another subject, or
        // moving a subject to another row, changes it.
        private fun digest(fingerprints: List<Fingerprint?>): String {
            val hash = MessageDigest.getInstance("SHA-256")
            for (fingerprint in fingerprints) {
                if (fingerprint == null) {
                    hash.update(NONE)
                    continue
                }
                hash.update(PRESENT)
                hash.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(fingerprint.keyVersion).array())
                hash.update(fingerprint.hash)
            }
            return hash.digest().toHexString()
        }
    }
}
