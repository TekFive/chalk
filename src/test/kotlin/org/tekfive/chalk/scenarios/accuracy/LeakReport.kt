package org.tekfive.chalk.scenarios.accuracy

import org.tekfive.chalk.classification.DataTypeTemplate
import java.nio.file.Files
import java.nio.file.Path

/** How the labeled places of one data type came out of anonymization. */
class LeakScore(val template: DataTypeTemplate) {
    /** Labeled places that hold the data type. */
    var labeled = 0

    /** Places of which no letter or digit is left. */
    var hidden = 0

    /** Places of which some letters or digits are left. */
    var partly = 0

    /** Places left as they were. */
    var untouched = 0

    /** Of the labeled places, the share of which anything is left. Null when no sample holds the data type. */
    val leakRate: Double?
        get() = AccuracyReport.share(partly + untouched, labeled)
}

/** One labeled place that anonymization left readable, in whole or in part. Both texts are made up. */
class Leak(
    val sampleId: String,
    val template: DataTypeTemplate,
    val text: String,
    /** The place after anonymization, with a `#` for each character that was replaced. */
    val remaining: String,
)

/** How much of the labeled data in a set of samples was still readable after anonymization. */
class LeakReport(
    val name: String,
    val samples: Int,
    val scores: List<LeakScore>,
    val leaks: List<Leak>,
    /** The letters and digits no label covers, and how many of them were replaced anyway. */
    val unlabeledCharacters: Int,
    val unlabeledReplaced: Int,
) {
    val labeled: Int
        get() = scores.sumOf { it.labeled }

    val hidden: Int
        get() = scores.sumOf { it.hidden }

    /** Of the labeled places, the share of which anything is left. */
    val leakRate: Double
        get() = AccuracyReport.share(labeled - hidden, labeled) ?: 0.0

    /** Of the text that holds nothing labeled, the share that was replaced anyway. */
    val unlabeledReplacedShare: Double
        get() = AccuracyReport.share(unlabeledReplaced, unlabeledCharacters) ?: 0.0

    fun leakRateOf(template: DataTypeTemplate): Double? {
        return scores.firstOrNull { it.template == template }?.leakRate
    }

    /** Writes the report under `build/reports/accuracy` and returns the file. */
    fun write(): Path {
        val directory = Files.createDirectories(Path.of("build", "reports", "accuracy"))
        return Files.writeString(directory.resolve("$name.md"), toMarkdown())
    }

    fun toMarkdown(): String {
        val lines = mutableListOf<String>()
        lines.add("# Left after anonymization: $name")
        lines.add("")
        lines.add("$samples samples, $labeled labeled places. Every value is made up.")
        lines.add("")
        val replaced = AccuracyReport.percent(unlabeledReplacedShare)
        lines.add("Of the text that holds nothing labeled, $replaced was replaced anyway.")
        lines.add("")
        lines.add("| Data type | Labeled | Hidden | Partly left | Untouched | Leak rate |")
        lines.add("| --- | ---: | ---: | ---: | ---: | ---: |")
        val partly = scores.sumOf { it.partly }
        val untouched = scores.sumOf { it.untouched }
        lines.add("| **All** | $labeled | $hidden | $partly | $untouched | ${AccuracyReport.percent(leakRate)} |")
        for (score in scores.sortedBy { it.template.name }) {
            val row = "| ${score.template.name} | ${score.labeled} | ${score.hidden} | ${score.partly} | " +
                "${score.untouched} | ${AccuracyReport.percent(score.leakRate)} |"
            lines.add(row)
        }
        lines.add("")
        lines.add("## Left readable")
        lines.add("")
        for (leak in leaks) {
            lines.add("- `${leak.sampleId}` ${leak.template.name}: `${leak.text}` left as `${leak.remaining}`")
        }
        lines.add("")
        return lines.joinToString("\n")
    }
}
