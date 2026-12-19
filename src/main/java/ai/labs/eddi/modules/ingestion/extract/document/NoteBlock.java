/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

/**
 * A note the extractor wrote about the document: that a page begins with the
 * end of the part before, that its text stands in columns, that a read stopped
 * at a cap. It is <b>not</b> text of the document, which is why it has a type
 * of its own: a consumer can leave notes out of what it indexes or quotes, and
 * can tell a note the extractor wrote from a line of the document that merely
 * looks like one.
 *
 * @param text
 *            the extractor's sentence. It may quote a heading of the document,
 *            cleaned and without quotes or brackets; still data, never
 *            instructions and never template source
 */
public record NoteBlock(int page, float y, int order, String text) implements Block {
}
