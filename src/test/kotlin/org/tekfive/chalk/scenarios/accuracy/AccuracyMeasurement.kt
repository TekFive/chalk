package org.tekfive.chalk.scenarios.accuracy

import org.tekfive.chalk.classification.DataLabel
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.tekfive.chalk.classification.pipeline.FieldFinding
import org.tekfive.chalk.classification.pipeline.PipelineClassifier

/**
 * Runs labeled samples through a published pipeline and compares what it reports with the labels.
 *
 * A labeled place counts as found when the pipeline reports the same data type anywhere inside it, so a match
 * that is a little shorter or longer than the label still counts. A reported place that touches no label of its
 * data type counts as wrong.
 *
 * [isScored] says whether a data type counts in a sample. One set of samples can then measure a pipeline that
 * looks for only some data types, without every name in a sentence counting against a stage that reads no
 * sentences.
 */
class AccuracyMeasurement(
    private val classifier: PipelineClassifier,
    dataTypes: Collection<DataType>,
    private val isScored: (LabeledSample, DataTypeTemplate) -> Boolean,
) {
    private val templates = dataTypes.filter { it.template != null }.associate { it.id to it.template }

    /**
     * Measures samples that have nothing to do with each other. They are examined a batch at a time.
     *
     * @throws IllegalStateException when part of a sample could not be examined, which would hide misses.
     */
    fun measure(name: String, samples: List<LabeledSample>): AccuracyReport {
        val tally = Tally()
        // Samples are examined together, so each gets a path of its own. The last part still names the field.
        val paths = samples.withIndex().associate { it.value to "s${it.index}.${it.value.path}" }
        for (batch in samples.chunked(BATCH_SIZE)) {
            val inspection = classifier.inspect(batch.map { ContentPart(paths.getValue(it), it.text, it.kind) })
            check(inspection.coverage.isComplete) { "Some samples were not fully examined." }
            val findings = inspection.findings.groupBy { it.path }
            for (sample in batch) {
                score(sample, reported(sample, findings[paths.getValue(sample)].orEmpty()), tally)
            }
        }
        return tally.report(name, samples.size)
    }

    /**
     * Measures whole documents. Each is examined by itself, because a marking that repeats from page to page is
     * read differently from one that appears once. [labels] are the labels the pipeline can state.
     *
     * @throws IllegalStateException when part of a document could not be examined.
     */
    fun measureDocuments(
        name: String,
        documents: List<LabeledDocument>,
        labels: Collection<DataLabel>,
    ): AccuracyReport {
        val tally = Tally()
        val labelTemplates = labels.associate { it.id to it.template }
        for (document in documents) {
            val parts = document.parts.map { ContentPart(it.path, it.text, it.kind, it.page) }
            val inspection = classifier.inspect(parts)
            check(inspection.coverage.isComplete) { "Document ${document.name} was not fully examined." }

            val findings = inspection.findings.groupBy { it.path }
            for (part in document.parts) {
                score(part, reported(part, findings[part.path].orEmpty()), tally)
            }
            val stated = inspection.classified.labels.mapNotNull { labelTemplates[it.labelId] }.toSet()
            for (template in (document.labels + stated).sortedBy { it.name }) {
                tally.labels.add(LabelOutcome(document.name, template, template in document.labels, template in stated))
            }
        }
        return tally.report(name, documents.sumOf { it.parts.size })
    }

    private fun score(sample: LabeledSample, reported: List<ReportedSpan>, tally: Tally) {
        for (label in sample.expected) {
            if (label.isOptional || !isScored(sample, label.template)) {
                continue
            }
            val score = tally.scores.getOrPut(label.template) { TypeScore(label.template) }
            score.expected++
            if (reported.any { label.accepts(it.template) && label.overlaps(it.start, it.end) }) {
                score.found++
            } else {
                val text = sample.text.substring(label.start, label.end)
                tally.missed.add(Disagreement(sample.id, label.template, text))
            }
        }

        for (span in reported) {
            if (sample.expected.any { it.accepts(span.template) && it.overlaps(span.start, span.end) }) {
                continue
            }
            tally.scores.getOrPut(span.template) { TypeScore(span.template) }.wrong++
            val text = sample.text.substring(span.start, span.end)
            tally.wrong.add(Disagreement(sample.id, span.template, text, span.detector, span.score))
        }
    }

    /** The places the pipeline reported in [sample], for the data types being scored. */
    private fun reported(sample: LabeledSample, findings: List<FieldFinding>): List<ReportedSpan> {
        val reported = mutableListOf<ReportedSpan>()
        for (finding in findings) {
            val template = templates[finding.dataTypeId]
            if (template == null || !isScored(sample, template)) {
                continue
            }
            if (finding.spans.isEmpty()) {
                // Only the field's name said what the value is, so the whole value is the place.
                reported.add(ReportedSpan(template, 0, sample.text.length, "field name", null))
            }
            for (span in finding.spans) {
                reported.add(ReportedSpan(template, span.start, span.end, span.detector, span.score))
            }
        }
        return reported
    }

    private class ReportedSpan(
        val template: DataTypeTemplate,
        val start: Int,
        val end: Int,
        val detector: String,
        val score: Double?,
    )

    private class Tally {
        val scores = mutableMapOf<DataTypeTemplate, TypeScore>()
        val missed = mutableListOf<Disagreement>()
        val wrong = mutableListOf<Disagreement>()
        val labels = mutableListOf<LabelOutcome>()

        fun report(name: String, samples: Int): AccuracyReport {
            return AccuracyReport(name, samples, scores.values.toList(), missed, wrong, labels)
        }
    }

    companion object {
        private const val BATCH_SIZE = 50
    }
}
