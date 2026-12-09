package org.tekfive.chalk.audit.data

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.jfk.JsonArray
import org.tekfive.jfk.JsonObject
import java.util.UUID

/** Builds and reads the payload of a data chain entry. A payload names records, paths, and data types, never values. */
internal object DataAuditPayload {
    const val SUBJECTS = "subjects"
    const val OUTPUTS = "outputs"
    const val INTENT_ENTRY_ID = "intentEntryId"
    const val ROW_COUNT = "rowCount"
    const val SUBJECT_REFERENCE = "subjectReference"
    private const val DIGEST = "digest"
    const val LINKS = "links"
    private const val RECORD_ID = "recordId"
    private const val PATHS = "paths"
    private const val WHOLE = "whole"
    private const val ROWS = "rows"

    /**
     * The payload form of [subjects]. A record in [wholeRecordIds] was named as a whole: its paths are the fields
     * it had at that moment, and it is marked so a reader knows no field was left out. A subject that names rows
     * is written with them. One written without rows covers every row of its record.
     */
    fun subjectItems(subjects: List<DataSubject>, wholeRecordIds: Set<UUID> = emptySet()): JsonArray {
        val items = mutableListOf<JsonObject>()
        for (subject in subjects) {
            val fields = mutableMapOf<String, Any?>(
                RECORD_ID to subject.recordId.toString(),
                PATHS to subject.paths.sorted(),
            )
            if (subject.recordId in wholeRecordIds) {
                fields[WHOLE] = true
            }
            if (subject.rows != null) {
                fields[ROWS] = subject.rows.toText()
            }
            items.add(JsonObject(fields))
        }
        return JsonArray(items)
    }

    fun recordIds(payload: JsonObject?): Set<UUID> {
        return subjects(payload).map { it.recordId }.toSet()
    }

    fun subjects(payload: JsonObject?): List<DataSubject> {
        return read(payload, SUBJECTS)
    }

    /** The fields a derivation made. */
    fun outputs(payload: JsonObject?): List<DataSubject> {
        return read(payload, OUTPUTS)
    }

    /** The records the payload names as a whole. */
    fun wholeRecordIds(payload: JsonObject?): Set<UUID> {
        val items = payload?.array(SUBJECTS) ?:
            return emptySet()

        val recordIds = mutableSetOf<UUID>()
        for (item in items.items) {
            if (item.reqObj[WHOLE].boolean == true) {
                recordIds.add(item.reqObj.reqUuid(RECORD_ID))
            }
        }
        return recordIds
    }

    private fun read(payload: JsonObject?, key: String): List<DataSubject> {
        val items = payload?.array(key) ?:
            return emptyList()

        val subjects = mutableListOf<DataSubject>()
        for (item in items.items) {
            val paths = mutableSetOf<String>()
            for (path in item.reqObj.reqArray(PATHS).items) {
                paths.add(path.reqString)
            }
            val rows = item.reqObj.string(ROWS)?.let { RowSet.parse(it) }
            subjects.add(DataSubject(item.reqObj.reqUuid(RECORD_ID), paths, rows))
        }
        return subjects
    }

    fun edges(outputRecordId: UUID, edges: List<LineageEdge>): JsonArray {
        val items = mutableListOf<JsonObject>()
        for (edge in edges) {
            items.add(
                JsonObject(
                    mapOf(
                        "outputRecordId" to outputRecordId.toString(),
                        "outputPath" to edge.outputPath,
                        "inputRecordId" to edge.input.recordId.toString(),
                        "inputPath" to edge.input.path,
                        "transform" to edge.transform,
                    ),
                ),
            )
        }
        return JsonArray(items)
    }

    fun ref(ref: ResourceRef): JsonObject {
        return JsonObject(mapOf("typeId" to ref.typeId.toString(), "id" to ref.id))
    }

    /** Each record a derivation was made from, how the rows line up with it, and the digest of that link. */
    fun links(links: List<StoredLink>): JsonArray {
        val items = mutableListOf<JsonObject>()
        for (link in links) {
            items.add(
                JsonObject(
                    mapOf(
                        "inputRecordId" to link.inputRecordId.toString(),
                        "kindId" to link.kind.id,
                        DIGEST to link.digest,
                    ),
                ),
            )
        }
        return JsonArray(items)
    }

    /** The digests of the links a derivation entry recorded. */
    fun linkDigests(payload: JsonObject?): Set<String> {
        val digests = mutableSetOf<String>()
        for (item in payload?.array(LINKS)?.items.orEmpty()) {
            digests.add(item.reqObj.reqString(DIGEST))
        }
        return digests
    }

    /**
     * Where the rows' subject references were found and how many rows had none, with the digest of the subjects
     * the rows were tied to. It never holds a reference.
     */
    fun subjectReference(definition: SubjectDefinition, assigned: AssignedSubjects): JsonObject {
        return JsonObject(
            mapOf(
                "path" to definition.path,
                "kindId" to definition.kind.id.toString(),
                "system" to ref(definition.system),
                "required" to definition.isRequired,
                "rowsWithout" to assigned.rowsWithout,
                DIGEST to assigned.digest,
            ),
        )
    }

    /** The digest of the subjects a record's rows were tied to when it was brought in, or null when it had none. */
    fun subjectDigest(payload: JsonObject?): String? {
        return payload?.obj(SUBJECT_REFERENCE)?.string(DIGEST)
    }

    /** Every statement of the classification with its source, so the history shows who or what classified the data. */
    fun classification(classified: ClassifiedData): JsonObject {
        val fields = mutableListOf<JsonObject>()
        for (field in classified.fields) {
            fields.add(
                JsonObject(
                    mapOf(
                        "path" to field.path,
                        "dataTypeId" to field.dataTypeId.toString(),
                        "source" to source(field.source),
                    ),
                ),
            )
        }
        val labels = mutableListOf<JsonObject>()
        for (label in classified.labels) {
            labels.add(JsonObject(mapOf("labelId" to label.labelId.toString(), "source" to source(label.source))))
        }
        return JsonObject(
            mapOf("fields" to JsonArray(fields), "labels" to JsonArray(labels), "complete" to classified.isComplete),
        )
    }

    private fun source(source: ClassificationSource): JsonObject {
        return when (source) {
            is ClassificationSource.Manual -> JsonObject(
                mapOf("kind" to "manual", "by" to source.by, "at" to source.at.toEpochMilli()),
            )

            // The score is text because audit hashes cannot hold a decimal exactly as a number.
            is ClassificationSource.Detected -> JsonObject(
                mapOf(
                    "kind" to "detected",
                    "classifierVersion" to source.classifierVersion,
                    "detector" to source.detector,
                    "score" to source.score.toString(),
                    "at" to source.at.toEpochMilli(),
                ),
            )
        }
    }
}
