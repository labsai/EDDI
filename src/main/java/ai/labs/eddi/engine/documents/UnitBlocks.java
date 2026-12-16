/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;

import java.util.List;
import java.util.Map;

/**
 * Part of a stored PDF as blocks in reading order, from
 * {@link DocumentStructureService#blocks}.
 *
 * @param blocks
 *            the part's text and image blocks; they hold no storage reference
 * @param imageRefs
 *            the storage reference of each {@link ImageBlock}'s stored image,
 *            by {@link ImageBlock#imageId()}: a derived {@code IMAGE} blob of
 *            the file, readable by whoever may read the file. For the server
 *            code that renders the blocks — never shown to a model
 * @param errors
 *            one sentence per image that could not be kept, for the caller to
 *            add to the turn's {@code attachments:errors}; never text from the
 *            document beyond its file name
 */
public record UnitBlocks(List<Block> blocks, Map<String, String> imageRefs, List<String> errors) {

    public UnitBlocks {
        blocks = List.copyOf(blocks);
        imageRefs = Map.copyOf(imageRefs);
        errors = List.copyOf(errors);
    }
}
