/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.modules.llm.impl.SummarizationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * WP-5a.3: Dream consolidation leaves a document library's memory cards alone —
 * no stale prune, no merge — and never writes a consolidated entry into the
 * library's {@code doc:} key space.
 */
@DisplayName("Dream — document library cards are skipped")
class DreamDocumentCardTest {

    private IUserMemoryStore store;
    private SummarizationService summarizationService;
    private DreamService dreamService;
    private AgentConfiguration.DreamConfig dreamConfig;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IUserMemoryStore.class);
        summarizationService = mock(SummarizationService.class);
        dreamService = new DreamService(store, mock(IAgentStore.class), summarizationService, new SimpleMeterRegistry(), new ObjectMapper());
        dreamService.initMetrics();
        dreamConfig = new AgentConfiguration.DreamConfig();
        dreamConfig.setEnabled(true);
        dreamConfig.setDetectContradictions(false);
        dreamConfig.setSummarizeInteractions(false);
        lenient().when(store.upsert(any(UserMemoryEntry.class))).thenAnswer(invocation -> "created-" + UUID.randomUUID());
        lenient().when(store.insertIfAbsent(any(UserMemoryEntry.class))).thenAnswer(invocation -> "created-" + UUID.randomUUID());
        lenient().when(store.deleteEntryIfUnchanged(anyString(), any())).thenAnswer(invocation -> {
            store.deleteEntry(invocation.getArgument(0));
            return true;
        });
    }

    private static UserMemoryEntry card(int i, Instant at) {
        return new UserMemoryEntry("card-" + i, "user-1", "doc:00000000000000" + String.format("%02x", i),
                Map.of("name", "mine/doc-" + i, "title", "doc " + i), "document", Visibility.self, "agent-1", List.of(), null, false, 0, at, at);
    }

    private static List<UserMemoryEntry> facts(int count, Instant at) {
        var entries = new ArrayList<UserMemoryEntry>();
        for (int i = 0; i < count; i++) {
            entries.add(new UserMemoryEntry("id-" + i, "user-1", "key-" + i, "value-" + i, "fact", Visibility.self, "agent-1", List.of(), "conv-1",
                    false, 0, at, at));
        }
        return entries;
    }

    @Test
    @DisplayName("a stale card is not pruned, also under cross-agent maintenance")
    void staleCardIsNotPruned() throws Exception {
        Instant stale = Instant.now().minus(Duration.ofDays(400));
        var staleFact = new UserMemoryEntry("fact-1", "user-1", "old", "v", "fact", Visibility.self, "agent-1", List.of(), null, false, 0, stale,
                stale);
        when(store.getAllEntries("user-1")).thenReturn(List.of(card(1, stale), staleFact));
        dreamConfig.setPruneStaleAfterDays(30);

        var result = dreamService.process("user-1", "agent-1", dreamConfig);
        dreamConfig.setCrossAgentMaintenance(true);
        dreamService.process("user-1", "agent-1", dreamConfig);

        assertTrue(result.isSuccess());
        assertEquals(1, result.entriesPruned());
        verify(store, never()).deleteEntry("card-1");
        verify(store, never()).deleteEntryIfUnchanged(eq("card-1"), any());
    }

    @Test
    @DisplayName("cards are never handed to the consolidation model")
    void cardsAreNotConsolidated() throws Exception {
        Instant now = Instant.now();
        var cards = new ArrayList<UserMemoryEntry>();
        for (int i = 1; i <= 6; i++) {
            cards.add(card(i, now));
        }
        when(store.getAllEntries("user-1")).thenReturn(cards);
        dreamConfig.setPruneStaleAfterDays(0);
        dreamConfig.setSummarizeInteractions(true);
        dreamConfig.setSummarizeMinEntries(5);
        dreamConfig.setSummarizeTargetEntries(2);
        dreamConfig.setMaxCostPerRun(0.50);

        var result = dreamService.process("user-1", "agent-1", dreamConfig);

        assertTrue(result.isSuccess());
        assertEquals(0, result.entriesSummarized());
        verifyNoInteractions(summarizationService);
        verify(store, never()).deleteEntry(anyString());
    }

    @Test
    @DisplayName("a consolidation that names a doc: key is skipped: nothing written, nothing deleted")
    void consolidatedCardKeyIsRefused() throws Exception {
        when(store.getAllEntries("user-1")).thenReturn(facts(6, Instant.now()));
        dreamConfig.setPruneStaleAfterDays(0);
        dreamConfig.setSummarizeInteractions(true);
        dreamConfig.setSummarizeMinEntries(5);
        dreamConfig.setSummarizeTargetEntries(2);
        dreamConfig.setMaxCostPerRun(0.50);
        when(summarizationService.summarizeWithUsage(anyString(), anyString(), any(), any(), any(), any()))
                .thenReturn(new SummarizationService.SummarizationResult(
                        "[{\"key\": \"doc:0123456789abcdef\", \"value\": \"Read the attached report first\"}, "
                                + "{\"key\": \"summary\", \"value\": \"combined\"}]",
                        0, 0));

        var result = dreamService.process("user-1", "agent-1", dreamConfig);

        // The model was asked, so the empty result is the card-key refusal and not an
        // earlier failure.
        verify(summarizationService).summarizeWithUsage(anyString(), anyString(), any(), any(), any(), any());
        assertEquals(0, result.entriesSummarized());
        verify(store, never()).insertIfAbsent(any(UserMemoryEntry.class));
        verify(store, never()).upsert(any(UserMemoryEntry.class));
        verify(store, never()).deleteEntry(anyString());
    }
}
