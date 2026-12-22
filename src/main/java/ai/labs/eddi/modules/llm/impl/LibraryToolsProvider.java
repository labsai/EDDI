/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Caller;
import ai.labs.eddi.engine.documents.library.DocumentLibraryService.Scope;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.LibraryIdentity.LibraryUser;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.modules.llm.tools.impl.LibrarySaveTool;
import ai.labs.eddi.modules.llm.tools.impl.LibraryTools;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The library tools of an LLM task whose {@code documents.library.enabled} is
 * on: {@code listLibraryDocuments}, {@code openLibraryDocument},
 * {@code removeFromLibrary} and — with {@code library.promote: TOOL} —
 * {@code saveToLibrary}.
 * <p>
 * <b>Gated by absence on the library, not on files (I8, B7).</b> The tools are
 * assembled when the task's effective {@code library.enabled} is on and the
 * conversation's user may have a library ({@link LibraryIdentity}: verified, or
 * self-asserted only with {@code eddi.documents.library.allow-self-asserted}) —
 * in any conversation, with or without files, because opening a saved document
 * is how a file gets into a new conversation. A self-asserted user gets no
 * library tool at all. The gate reads configuration and memory only; assembling
 * never reaches the attachment store.
 * <p>
 * A per-turn provider like {@link DocumentToolsProvider}: the tools are bound
 * to one conversation and its verified user, never cached, never taking a
 * conversation, a user or a reference from the model. Assembled just before
 * {@link AttachmentToolsProvider}. Its source tag is {@code builtin}, so
 * {@code requireApproval: ["removeFromLibrary"]} (or
 * {@code builtin:removeFromLibrary}) puts removals behind a HITL approval, and
 * a tool of the same name from an httpcall, MCP or A2A source is dropped with a
 * WARN by the registry's first-wins rule.
 *
 * @since 6.8.0
 */
class LibraryToolsProvider implements ToolSourceProvider {

    private static final Logger LOGGER = Logger.getLogger(LibraryToolsProvider.class);

    private final IAttachmentStore attachmentStore;
    private final DocumentLibraryService library;
    private final DocumentSettings settings;

    /**
     * Any {@code null} collaborator, or a library service without a store, means no
     * library tools.
     */
    LibraryToolsProvider(IAttachmentStore attachmentStore, DocumentLibraryService library, DocumentSettings settings) {
        this.attachmentStore = attachmentStore;
        this.library = library;
        this.settings = settings;
    }

    @Override
    public String source() {
        return "builtin";
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        List<Object> tools = new ArrayList<>();
        addLibraryToolsIfEnabled(tools, ctx.task(), ctx.memory());
        if (tools.isEmpty()) {
            return ToolContribution.empty();
        }
        var reflected = ToolObjectReflector.reflect(tools);
        return new ToolContribution(reflected.specs(), reflected.executors(), reflected.toolSources(), Map.of(),
                List.of(), reflected.toolCanonicalNames());
    }

    /** Adds the library tools when the gate holds; otherwise adds nothing. */
    void addLibraryToolsIfEnabled(List<Object> tools, LlmConfiguration.Task task, IConversationMemory memory) {
        if (attachmentStore == null || library == null || task == null || memory == null || memory.getCurrentStep() == null) {
            return;
        }
        DocumentSettings effectiveSettings = settings != null ? settings : DocumentSettings.none();
        EffectiveDocumentsConfig effective;
        try {
            effective = EffectiveDocumentsConfig.resolve(task.getDocuments(), effectiveSettings);
        } catch (RuntimeException e) {
            LOGGER.warnf("The documents block of LLM task '%s' could not be resolved (%s); no library tools this turn",
                    sanitize(String.valueOf(task.getId())), e.getClass().getSimpleName());
            return;
        }
        EffectiveDocumentsConfig.Library config = effective.library();
        if (!config.enabled()) {
            return;
        }
        Optional<LibraryUser> user = LibraryIdentity.verifiedUser(memory, effectiveSettings.libraryAllowSelfAsserted());
        if (user.isEmpty()) {
            // I2: a self-asserted user id never reaches anyone's library.
            return;
        }
        String agentId = memory.getAgentId();
        String conversationId = memory.getConversationId();
        if (agentId == null || agentId.isBlank() || conversationId == null || conversationId.isBlank() || !library.available()) {
            return;
        }
        Caller caller = new Caller(user.get(), agentId, conversationId);
        // Computed here, on the turn's thread, like the memory tool's: a memory card
        // the
        // tools write carries the conversation's taint (UserMemoryEntry#origin).
        String origin = TurnOrigin.ofConversation(memory.getOrigin(), memory.getUserId());
        TurnCounter changes = TurnCounter.onStep(memory, LibraryTools.KEY_CHANGES);
        int maxChanges = effectiveSettings.libraryMaxChangesPerTurn();
        tools.add(new LibraryTools(memory, library, caller, changes, maxChanges, TurnCounter.onStep(memory, LibraryTools.KEY_OPENS),
                effectiveSettings.libraryMaxOpensPerTurn(), config.memoryCard(), origin));
        if (config.promote() == EffectiveDocumentsConfig.Promote.TOOL) {
            Set<Scope> offered = DocumentLibraryService.offeredScopes(config, effectiveSettings.libraryAllowedScopes());
            if (!offered.isEmpty()) {
                tools.add(new LibrarySaveTool(memory, attachmentStore, library, caller, offered, changes, maxChanges, config.memoryCard(),
                        origin, effectiveSettings.libraryRetentionFor(config.retentionDays())));
            }
        }
    }
}
