/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBusyException;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.OutlinePart;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("StructureStage")
class StructureStageTest {

    @Test
    @DisplayName("a window that is not read because every thread is busy gives its pages back before the job is postponed")
    void busyWindowIsRefunded() throws Exception {
        var extractor = mock(PdfStructureExtractor.class);
        when(extractor.window(any(), anyInt(), anyInt(), anyInt(), any(), any())).thenThrow(new ExtractionBusyException("busy"));
        var outlineStage = mock(OutlineStage.class);
        when(outlineStage.ensure(any())).thenReturn(new OutlinePart(25, "hash", List.of(), List.of()));
        var context = mock(DocumentJobStage.Context.class);
        when(context.job()).thenReturn(mock(DocumentJob.class));
        when(context.attachments()).thenReturn(mock(IAttachmentStore.class));
        when(context.progress()).thenReturn(new Progress(0, List.of(), 0, 0, 0.0));
        when(context.windowPages()).thenReturn(10);
        when(context.chargePages(anyInt())).thenReturn(true);

        assertThrows(DocumentJobStage.Postponed.class, () -> new StructureStage(extractor, outlineStage).run(context));

        InOrder order = inOrder(context);
        order.verify(context).chargePages(10);
        order.verify(context).refundPages(10);
    }
}
