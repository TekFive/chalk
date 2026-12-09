package org.tekfive.chalk.scenarios.accuracy

import org.tekfive.chalk.classification.DataLabelTemplate

/**
 * One made-up document as an application hands it over: its properties, and for each page its header, footer,
 * and body, with the data each part holds and the handling labels the document's own markings state.
 */
class LabeledDocument(
    val name: String,
    val parts: List<LabeledSample>,
    /** The labels a classifier should state for the document. A marking only quoted in the body states none. */
    val labels: Set<DataLabelTemplate>,
) {
    companion object {
        private const val LABELS = "LABELS ::"

        /**
         * Reads `accuracy/documents/[name].txt`. One line is `LABELS :: A, B`, or `LABELS ::` for a document that
         * states none. Every other line is a part, written as `LabeledSample.parse` reads it, with a path of its
         * own.
         */
        fun load(name: String): LabeledDocument {
            val parts = mutableListOf<LabeledSample>()
            var labels: Set<DataLabelTemplate>? = null
            for ((number, line) in LabeledSample.lines("documents/$name")) {
                if (line.startsWith(LABELS)) {
                    val names = line.removePrefix(LABELS).split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    labels = names.map { DataLabelTemplate.valueOf(it) }.toSet()
                } else {
                    parts.add(LabeledSample.parse("$name:$number", line))
                }
            }

            val stated = requireNotNull(labels) { "Document $name has no '$LABELS' line." }
            require(parts.map { it.path }.toSet().size == parts.size) { "Two parts of $name share a path." }
            return LabeledDocument(name, parts, stated)
        }
    }
}
