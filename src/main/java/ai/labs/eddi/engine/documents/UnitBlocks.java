/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.modules.ingestion.extract.document.AudioBlock;
import ai.labs.eddi.modules.ingestion.extract.document.Block;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;

import java.util.List;
import java.util.Map;

/**
 * Part of a stored PDF as blocks in reading order, from
 * {@link DocumentStructureService#blocks}.
 *
 * @param blocks
 *            the part's text, image and audio blocks; they hold no storage
 *            reference
 * @param imageRefs
 *            the storage reference of each {@link ImageBlock}'s stored image,
 *            by {@link ImageBlock#imageId()}: a derived {@code IMAGE} blob of
 *            the file, readable by whoever may read the file. For the server
 *            code that renders the blocks — never shown to a model
 * @param audioRefs
 *            the storage reference of each {@link AudioBlock}'s stored file, by
 *            {@link AudioBlock#audioId()}: a derived {@code AUDIO} blob of the
 *            file, on the same terms
 * @param errors
 *            one sentence per image, audio file or table file that could not be
 *            kept, for the caller to add to the turn's
 *            {@code attachments:errors}; never text from the document beyond
 *            its file name
 * @param tableRefs
 *            the storage reference of the derived {@code TABLE} file (CSV) of
 *            each table longer than {@code tables.maxInlineRows}, by
 *            {@code TableBlock#tableId()}; never shown to a model
 */
public record UnitBlocks(List<Block> blocks, Map<String, String> imageRefs, Map<String, String> audioRefs, List<String> errors,
        Map<String, String> tableRefs) {

    public UnitBlocks {
        blocks = List.copyOf(blocks);
        imageRefs = Map.copyOf(imageRefs);
        audioRefs = Map.copyOf(audioRefs);
        errors = List.copyOf(errors);
        tableRefs = tableRefs == null ? Map.of() : Map.copyOf(tableRefs);
    }

    /** Blocks without table files. */
    public UnitBlocks(List<Block> blocks, Map<String, String> imageRefs, Map<String, String> audioRefs, List<String> errors) {
        this(blocks, imageRefs, audioRefs, errors, Map.of());
    }

    /** Blocks without audio or table files. */
    public UnitBlocks(List<Block> blocks, Map<String, String> imageRefs, List<String> errors) {
        this(blocks, imageRefs, Map.of(), errors, Map.of());
    }
}
