package org.tekfive.chalk.scenarios.accuracy

import org.tekfive.chalk.anonymization.AnonymizedPart
import org.tekfive.chalk.anonymization.Anonymizer
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.pipeline.ContentPart

/**
 * Anonymizes labeled samples and counts how much of the labeled data can still be read afterward.
 *
 * A labeled place is hidden only when none of its letters and digits is left. A name of which the surname is
 * left counts as a leak, where the accuracy measurement would count the name as found.
 *
 * [isScored] says whether a data type counts in a sample, as it does for `AccuracyMeasurement`.
 */
class LeakMeasurement(
    private val anonymizer: Anonymizer,
    private val isScored: (LabeledSample, DataTypeTemplate) -> Boolean,
) {
    /** Measures samples that have nothing to do with each other. They are anonymized a batch at a time. */
    fun measure(name: String, samples: List<LabeledSample>): LeakReport {
        val tally = Tally()
        // Samples are anonymized together, so each gets a path of its own. The last part still names the field.
        val paths = samples.withIndex().associate { it.value to "s${it.index}.${it.value.path}" }
        for (batch in samples.chunked(BATCH_SIZE)) {
            val anonymized = anonymizer.anonymize(batch.map { ContentPart(paths.getValue(it), it.text, it.kind) })
            for ((index, sample) in batch.withIndex()) {
                score(sample, anonymized.parts[index], tally)
            }
        }
        return tally.report(name, samples.size)
    }

    /** Measures whole documents. Each is anonymized by itself, as an application would hand it over. */
    fun measureDocuments(name: String, documents: List<LabeledDocument>): LeakReport {
        val tally = Tally()
        for (document in documents) {
            val parts = document.parts.map { ContentPart(it.path, it.text, it.kind, it.page) }
            val anonymized = anonymizer.anonymize(parts)
            for ((index, part) in document.parts.withIndex()) {
                score(part, anonymized.parts[index], tally)
            }
        }
        return tally.report(name, documents.sumOf { it.parts.size })
    }

    private fun score(sample: LabeledSample, part: AnonymizedPart, tally: Tally) {
        val isKept = keptCharacters(sample, part)
        val isLabeled = BooleanArray(sample.text.length)
        for (label in sample.expected) {
            isLabeled.fill(true, label.start, label.end)
            if (label.isOptional || !isScored(sample, label.template)) {
                continue
            }
            score(sample, label, isKept, tally)
        }

        for ((index, character) in sample.text.withIndex()) {
            if (isLabeled[index] || !character.isLetterOrDigit()) {
                continue
            }
            tally.unlabeledCharacters++
            if (!isKept[index]) {
                tally.unlabeledReplaced++
            }
        }
    }

    private fun score(sample: LabeledSample, label: ExpectedSpan, isKept: BooleanArray, tally: Tally) {
        var characters = 0
        var kept = 0
        val remaining = StringBuilder()
        for (index in label.start..<label.end) {
            val character = sample.text[index]
            if (!isKept[index]) {
                remaining.append(REPLACED)
            } else {
                remaining.append(character)
            }
            if (character.isLetterOrDigit()) {
                characters++
                if (isKept[index]) {
                    kept++
                }
            }
        }

        val score = tally.scores.getOrPut(label.template) { LeakScore(label.template) }
        score.labeled++
        if (kept == 0) {
            score.hidden++
            return
        }
        if (kept == characters) {
            score.untouched++
        } else {
            score.partly++
        }
        val text = sample.text.substring(label.start, label.end)
        tally.leaks.add(Leak(sample.id, label.template, text, remaining.toString()))
    }

    /**
     * Which characters of the sample are still in the anonymized text. The new text is put back together from
     * the positions the anonymizer reports and compared with the text it returned, so a replacement that was
     * reported and not made cannot count as hiding anything.
     */
    private fun keptCharacters(sample: LabeledSample, part: AnonymizedPart): BooleanArray {
        val isKept = BooleanArray(sample.text.length) { true }
        val newText = part.text
        if (newText == null) {
            isKept.fill(false)
            return isKept
        }

        val rebuilt = StringBuilder()
        var position = 0
        for (replacement in part.replacements) {
            rebuilt.append(sample.text, position, replacement.start)
            rebuilt.append(newText, replacement.newStart, replacement.newEnd)
            isKept.fill(false, replacement.start, replacement.end)
            position = replacement.end
        }
        rebuilt.append(sample.text, position, sample.text.length)
        check(rebuilt.toString() == newText) { "The positions reported for ${sample.id} do not give its new text." }
        return isKept
    }

    private class Tally {
        val scores = mutableMapOf<DataTypeTemplate, LeakScore>()
        val leaks = mutableListOf<Leak>()
        var unlabeledCharacters = 0
        var unlabeledReplaced = 0

        fun report(name: String, samples: Int): LeakReport {
            return LeakReport(name, samples, scores.values.toList(), leaks, unlabeledCharacters, unlabeledReplaced)
        }
    }

    companion object {
        private const val BATCH_SIZE = 50
        private const val REPLACED = '#'
    }
}
