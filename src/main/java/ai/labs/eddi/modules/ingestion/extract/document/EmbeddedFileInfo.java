/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

/**
 * A file embedded in a document, as the manifest lists it: what it is, never
 * its bytes.
 *
 * <p>
 * Listed from the document's {@code EmbeddedFiles} name tree and its pages'
 * {@code FileAttachment} annotations, the first time an agent that takes audio
 * reads the document ({@link DocumentManifest#embeddedFilesListed()}). Listing
 * reads only a file's first bytes; only audio is ever extracted, so an
 * executable, an archive, a nested PDF or a web page is listed here and never
 * stored, opened or expanded.
 *
 * @param name
 *            the file name the document gives, cleaned and without any folder
 *            part, as data — never a path to open
 * @param mimeType
 *            the type recognised from the file's own first bytes, or null when
 *            not recognised; never taken from the name or the declared subtype
 * @param bytes
 *            the declared size, or -1 when the document does not say
 * @param page
 *            the 1-based page the file is attached to, or null for a file in
 *            the document-level name tree
 * @param seconds
 *            for an audio file, its duration as its headers give it when they
 *            can be read from its first bytes; otherwise null
 */
public record EmbeddedFileInfo(String name, String mimeType, long bytes, Integer page, Double seconds) {

    /** Whether the file's bytes are audio. */
    public boolean audio() {
        return mimeType != null && mimeType.startsWith("audio/");
    }
}
