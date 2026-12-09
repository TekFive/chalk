package org.tekfive.chalk.scenarios.accuracy

import org.tekfive.chalk.classification.DataLabelTemplate
import org.tekfive.chalk.classification.DataTypeTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/** How one data type did over a set of samples. */
class TypeScore(val template: DataTypeTemplate) {
    /** Labeled places that hold the data type. */
    var expected = 0

    /** Labeled places a classifier reported. */
    var found = 0

    /** Places a classifier reported that no label covers. */
    var wrong = 0

    /** Of the places reported, the share that were right. Null when nothing was reported. */
    val precision: Double?
        get() = AccuracyReport.share(found, found + wrong)

    /** Of the labeled places, the share that were reported. Null when no sample holds the data type. */
    val recall: Double?
        get() = AccuracyReport.share(found, expected)
}

/** One place where a classifier and the labels disagree. [text] is made-up sample text. */
class Disagreement(
    val sampleId: String,
    val template: DataTypeTemplate,
    val text: String,
    /** What reported it. Null for a labeled place that nothing reported. */
    val detector: String? = null,
    /** How sure the detector was, from 0 to 1. Null for a miss, and for a report that came from a field's name. */
    val score: Double? = null,
)

/** Whether one document was given one handling label, and whether it should have been. */
class LabelOutcome(
    val document: String,
    val template: DataLabelTemplate,
    val isExpected: Boolean,
    val isStated: Boolean,
)

/** What a classifier found in a set of labeled samples, compared with the labels. */
class AccuracyReport(
    val name: String,
    val samples: Int,
    val scores: List<TypeScore>,
    val missed: List<Disagreement>,
    val wrong: List<Disagreement>,
    /** One entry for each label a document should carry or was given. Empty when no documents were measured. */
    val labels: List<LabelOutcome> = emptyList(),
) {
    /** The documents' labels that were stated, as `document: LABEL`. */
    val labelsFound: List<String>
        get() = labels.filter { it.isExpected && it.isStated }.map { "${it.document}: ${it.template.name}" }

    /** The documents' labels that were not stated. */
    val labelsMissed: List<String>
        get() = labels.filter { it.isExpected && !it.isStated }.map { "${it.document}: ${it.template.name}" }

    /** Labels stated for a document that does not carry them. */
    val labelsWrong: List<String>
        get() = labels.filter { !it.isExpected && it.isStated }.map { "${it.document}: ${it.template.name}" }

    val expected: Int
        get() = scores.sumOf { it.expected }

    val found: Int
        get() = scores.sumOf { it.found }

    val precision: Double
        get() = share(found, found + wrong.size) ?: 0.0

    val recall: Double
        get() = share(found, expected) ?: 0.0

    fun recallOf(template: DataTypeTemplate): Double? {
        return scores.firstOrNull { it.template == template }?.recall
    }

    /** Writes the report under `build/reports/accuracy` and returns the file. */
    fun write(): Path {
        val directory = Files.createDirectories(Path.of("build", "reports", "accuracy"))
        return Files.writeString(directory.resolve("$name.md"), toMarkdown())
    }

    fun toMarkdown(): String {
        val lines = mutableListOf<String>()
        lines.add("# Classification accuracy: $name")
        lines.add("")
        lines.add("$samples samples, $expected labeled places. Every value is made up.")
        lines.add("")
        lines.add("| Data type | Labeled | Found | Missed | Wrong | Precision | Recall |")
        lines.add("| --- | ---: | ---: | ---: | ---: | ---: | ---: |")
        val total = "| **All** | $expected | $found | ${expected - found} | ${wrong.size} | ${percent(precision)} | " +
            "${percent(recall)} |"
        lines.add(total)
        for (score in scores.sortedBy { it.template.name }) {
            val missedCount = score.expected - score.found
            val row = "| ${score.template.name} | ${score.expected} | ${score.found} | $missedCount | " +
                "${score.wrong} | ${percent(score.precision)} | ${percent(score.recall)} |"
            lines.add(row)
        }
        if (labels.isNotEmpty()) {
            lines.add("")
            lines.add("## Handling labels")
            lines.add("")
            lines.add("| Document | Label | Should be stated | Stated |")
            lines.add("| --- | --- | --- | --- |")
            for (outcome in labels) {
                val row = "| ${outcome.document} | ${outcome.template.name} | ${yesNo(outcome.isExpected)} | " +
                    "${yesNo(outcome.isStated)} |"
                lines.add(row)
            }
        }
        lines.add("")
        lines.add("## Missed")
        lines.add("")
        for (miss in missed) {
            lines.add("- `${miss.sampleId}` ${miss.template.name}: `${miss.text}`")
        }
        lines.add("")
        lines.add("## Wrong")
        lines.add("")
        for (extra in wrong) {
            val score = extra.score?.let { " at ${"%.2f".format(Locale.ROOT, it)}" } ?: ""
            lines.add("- `${extra.sampleId}` ${extra.template.name} by ${extra.detector}$score: `${extra.text}`")
        }
        lines.add("")
        return lines.joinToString("\n")
    }

    companion object {
        private const val PERCENT = 100

        fun share(part: Int, whole: Int): Double? {
            if (whole == 0) {
                return null
            }
            return part.toDouble() / whole
        }

        private fun yesNo(value: Boolean): String {
            if (value) {
                return "yes"
            }
            return "no"
        }

        private fun percent(share: Double?): String {
            if (share == null) {
                return "n/a"
            }
            return String.format(Locale.ROOT, "%.0f%%", share * PERCENT)
        }
    }
}
