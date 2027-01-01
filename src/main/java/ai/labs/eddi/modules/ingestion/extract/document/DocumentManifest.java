/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract.document;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The structure of one document: its units and what the extractor noticed,
 * never its bytes or its text.
 *
 * @param rootRef
 *            the storage reference of the uploaded file this describes
 * @param sha256
 *            lower-case hex SHA-256 of the file's bytes
 * @param pageCount
 *            the document's page count
 * @param splitUsed
 *            the strategy that produced the units —
 *            {@link SplitStrategy#OUTLINE}, {@link SplitStrategy#HEADINGS} or
 *            {@link SplitStrategy#PAGES}, whatever was asked for
 * @param units
 *            parents before their children, in document order
 * @param embeddedFiles
 *            files embedded in the document, in document order: annotation
 *            attachments by page, then the name tree's; empty until they are
 *            listed
 * @param warnings
 *            what a reader of the manifest should know, in plain language.
 *            Never text taken from the document
 * @param repeatedImages
 *            lower-case hex SHA-256 of the raw stream of every image that
 *            recurs across the document — a logo, a page decoration — and is
 *            left out of its units' blocks; {@code null} while the document's
 *            images have not been counted. Counting them also fills each unit's
 *            {@link DocumentUnit#imageCount()}. Hashes of bytes, never bytes
 * @param embeddedFilesListed
 *            whether {@code embeddedFiles} has been filled — the first time an
 *            agent that takes audio reads the document. Listing them also fills
 *            each unit's {@link DocumentUnit#audioCount()}. False in a manifest
 *            stored before files were listed
 */
public record DocumentManifest(String rootRef, String sha256, int pageCount, SplitStrategy splitUsed,
        List<DocumentUnit> units, List<EmbeddedFileInfo> embeddedFiles, List<String> warnings,
        List<String> repeatedImages, boolean embeddedFilesListed) {

    public DocumentManifest {
        units = units == null ? List.of() : List.copyOf(units);
        embeddedFiles = embeddedFiles == null ? List.of() : List.copyOf(embeddedFiles);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        repeatedImages = repeatedImages == null ? null : List.copyOf(repeatedImages);
    }

    /** A manifest whose images have not been counted nor its files listed. */
    public DocumentManifest(String rootRef, String sha256, int pageCount, SplitStrategy splitUsed,
            List<DocumentUnit> units, List<EmbeddedFileInfo> embeddedFiles, List<String> warnings) {
        this(rootRef, sha256, pageCount, splitUsed, units, embeddedFiles, warnings, null, false);
    }

    /** A manifest whose files have not been listed. */
    public DocumentManifest(String rootRef, String sha256, int pageCount, SplitStrategy splitUsed,
            List<DocumentUnit> units, List<EmbeddedFileInfo> embeddedFiles, List<String> warnings, List<String> repeatedImages) {
        this(rootRef, sha256, pageCount, splitUsed, units, embeddedFiles, warnings, repeatedImages, false);
    }

    /** Whether the document's images have been counted. */
    public boolean imagesCounted() {
        return repeatedImages != null;
    }

    /**
     * The units no other unit is part of: together they cover every page once, in
     * document order.
     */
    public List<DocumentUnit> leaves() {
        Set<String> parents = units.stream().map(DocumentUnit::parentId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        return units.stream().filter(unit -> !parents.contains(unit.id())).toList();
    }
}
