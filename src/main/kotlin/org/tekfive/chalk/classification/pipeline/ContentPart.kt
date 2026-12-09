package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.recognizer.ContentKind

/**
 * One piece of content to examine: a field of a record, a block of a document, a page header.
 *
 * The application decides how content is divided and gives each part a [path]. A classification states data types
 * by path, and a position in a finding counts from the start of that part's [text], so a path should name one
 * part. Parts that repeat, such as the header of each page, may share a path when each names its [page].
 */
class ContentPart(
    val path: String,
    val text: String,
    val kind: ContentKind = ContentKind.FIELD,
    /** The page of a document the part is on, counted from 1. Null for content that has no pages. */
    val page: Int? = null,
)
