/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;

import java.util.function.Supplier;

/**
 * Where a {@code documentSplit} gets its document's structure (WP 3.2): the one
 * seam between the split and how a manifest becomes available.
 * <p>
 * Today the structure is always computed inline ({@link #inline}): the manifest
 * is read or extracted on the spot, so {@code waitForStructure} has nothing to
 * wait for. Once large documents are processed by a background job (WP 4.3b),
 * an implementation backed by the job returns the job's manifest and, when
 * {@code waitForStructure} is {@code true}, waits for it to be {@code READY} or
 * {@code PARTIAL} up to the phase timeout.
 *
 * @since 6.7.0
 */
@FunctionalInterface
public interface StructureAvailability {

    /**
     * The manifest of a stored PDF under {@code split}.
     *
     * @param storageRef
     *            the stored PDF
     * @param conversationId
     *            the conversation asking — the authorization boundary
     * @param split
     *            how to cut it
     * @param waitForStructure
     *            whether to wait for a structure that is still being computed
     * @throws SelectorException
     *             when the file cannot be read as a PDF, or the conversation may
     *             not read it
     */
    DocumentManifest manifest(String storageRef, String conversationId, SplitConfig split, boolean waitForStructure);

    /**
     * Computes the structure on the spot through the document structure service;
     * {@code waitForStructure} has nothing to wait for. A service that cannot be
     * had fails as "not found".
     */
    static StructureAvailability inline(Supplier<DocumentStructureService> structure) {
        return (storageRef, conversationId, split, waitForStructure) -> {
            DocumentStructureService service = structure.get();
            if (service == null) {
                throw new SelectorException(SelectorException.Reason.NOT_FOUND, "no document service is available");
            }
            return service.manifest(storageRef, conversationId, split);
        };
    }
}
