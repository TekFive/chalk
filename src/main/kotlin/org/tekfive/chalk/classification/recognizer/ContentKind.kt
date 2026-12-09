package org.tekfive.chalk.classification.recognizer

import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType

/**
 * What a piece of content is, as the application that hands it over knows it. A recognizer reads only the kinds it
 * names, so a marking is looked for in a page header and not in a sentence that happens to mention one.
 *
 * An entry's id is stored in published pipeline versions and never changes.
 */
enum class ContentKind(
    override val id: Int,
    override val displayName: String,
    /** True when the last part of the content's path names what the value is, as a column name does. */
    val hasFieldName: Boolean,
    /** True when the content can hold sentences, which is what a language model reads. */
    val isReadByModels: Boolean,
) : DataEnum {
    /** A named value of a record: a database column, a JSON property, a form field. */
    FIELD(1, "Field", hasFieldName = true, isReadByModels = true),

    /** Text with no structure the application knows of, such as a message or a file read as plain text. */
    TEXT(2, "Text", hasFieldName = false, isReadByModels = true),

    /** One cell of a table. Its path ends in the name of its column. */
    TABLE_CELL(3, "Table cell", hasFieldName = true, isReadByModels = true),

    /** A property stored with a file, such as its author or a sensitivity label. Its path ends in the name. */
    DOCUMENT_PROPERTY(4, "Document property", hasFieldName = true, isReadByModels = false),

    /** The text repeated at the top of a page. */
    DOCUMENT_HEADER(5, "Document header", hasFieldName = false, isReadByModels = false),

    /** The text repeated at the bottom of a page. */
    DOCUMENT_FOOTER(6, "Document footer", hasFieldName = false, isReadByModels = false),

    /** A block of the cover or first page, where a document states how it must be handled. */
    DOCUMENT_OPENING(7, "Document opening", hasFieldName = false, isReadByModels = true),

    /** A block of a document's text after its opening. */
    DOCUMENT_BODY(8, "Document body", hasFieldName = false, isReadByModels = true),
    ;

    companion object : DataEnumColumnType<ContentKind>() {
        /**
         * Where a document states how it must be handled: its page headers and footers, its opening, and its
         * properties. Unstructured text counts too, because nothing says which of its lines were a header.
         */
        val markingZones: List<ContentKind> = listOf(
            DOCUMENT_HEADER,
            DOCUMENT_FOOTER,
            DOCUMENT_OPENING,
            DOCUMENT_PROPERTY,
            TEXT,
        )

        /** Where a line that reads like a marking is content, not a marking of the document. */
        val outsideMarkingZones: List<ContentKind> = listOf(DOCUMENT_BODY, TABLE_CELL, FIELD)

        /** Every kind that holds the running text of a document. */
        val documentText: List<ContentKind> = listOf(
            DOCUMENT_HEADER,
            DOCUMENT_FOOTER,
            DOCUMENT_OPENING,
            DOCUMENT_BODY,
            TEXT,
        )
    }
}
