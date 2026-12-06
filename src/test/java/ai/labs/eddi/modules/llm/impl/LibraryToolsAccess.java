/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;

import java.util.List;

/**
 * Test-only access to the package-private {@link LibraryToolsProvider}, so the
 * library authorization matrix can assemble the tools exactly as a turn does.
 */
public final class LibraryToolsAccess {

    private LibraryToolsAccess() {
    }

    /** Adds the library tools the gate allows for this task and memory. */
    public static void assemble(IAttachmentStore store, DocumentLibraryService library, DocumentSettings settings,
                                LlmConfiguration.Task task, IConversationMemory memory, List<Object> sink) {
        new LibraryToolsProvider(store, library, settings).addLibraryToolsIfEnabled(sink, task, memory);
    }
}
