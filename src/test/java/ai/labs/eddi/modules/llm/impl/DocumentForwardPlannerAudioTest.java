/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Capabilities;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Form;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Sizes;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@link DocumentForwardPlanner} with {@code audio.extract}. */
@DisplayName("DocumentForwardPlanner — embedded audio")
class DocumentForwardPlannerAudioTest {

    private static final long MB = 1024L * 1024;
    private static final AttachmentSelector PAGES = new AttachmentSelector("65a1b2c3d4e5f60718293a4b", "3-5", null, null);

    private static EffectiveDocumentsConfig config(String json) throws Exception {
        return EffectiveDocumentsConfig.resolve(new ObjectMapper().readValue(json, DocumentsConfig.class), DocumentSettings.none());
    }

    @Test
    @DisplayName("a part for a model without native PDFs goes as blocks when the task takes audio, as text otherwise")
    void audioMakesBlocks() throws Exception {
        var audio = config("{\"audio\":{\"extract\":true}}");
        var off = config("{\"audio\":{\"extract\":false}}");
        assertEquals(Form.BLOCKS, DocumentForwardPlanner.plan(PAGES, new Capabilities(false, false, true), null, audio));
        assertEquals(Form.RANGE_TEXT, DocumentForwardPlanner.plan(PAGES, new Capabilities(false, false, true), null, off));
    }

    @Test
    @DisplayName("a model that reads PDFs still gets the native slice: audio arrives only in BLOCKS form")
    void nativeSliceStays() throws Exception {
        var audio = config("{\"audio\":{\"extract\":true}}");
        assertEquals(Form.SLICE_NATIVE,
                DocumentForwardPlanner.plan(PAGES, new Capabilities(true, false, true), Sizes.beforeSlice(10 * MB, 20 * MB), audio));
    }

    @Test
    @DisplayName("an expansion counts each unit's audio tokens")
    void expansionCountsAudio() {
        var u1 = new DocumentUnit("u1", "A", 1, null, 1, 2, 1_000, 0, 0, 1);
        var u2 = new DocumentUnit("u2", "B", 1, null, 3, 4, 1_000, 0, 0, 0);
        assertEquals(2, DocumentForwardPlanner.expansion(List.of(u1, u2), 2_500, 0, 12_000).included().size());
        var withAudio = DocumentForwardPlanner.expansion(List.of(u1, u2), 2_500, 0, 12_000, u -> u.audioCount() * 1_000L);
        assertEquals(List.of("u1"), withAudio.included().stream().map(DocumentUnit::id).toList());
    }
}
