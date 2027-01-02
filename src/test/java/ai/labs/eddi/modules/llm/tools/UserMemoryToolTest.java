/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link UserMemoryTool}.
 */
class UserMemoryToolTest {

    private IUserMemoryStore store;
    private UserMemoryTool tool;
    private AgentConfiguration.UserMemoryConfig config;

    @BeforeEach
    void setUp() {
        store = mock(IUserMemoryStore.class);
        config = new AgentConfiguration.UserMemoryConfig();
        // Use defaults (maxKeyLength=100, maxValueLength=1000, maxWritesPerTurn=10,
        // maxEntriesPerUser=500)
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
    }

    @Test
    void rememberFact_shouldStoreEntrySuccessfully() throws Exception {
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsert(any())).thenReturn("entry-id-1");

        String result = tool.rememberFact("favorite_color", "blue", "preference", "self");

        assertTrue(result.contains("✅ Remembered"));
        assertTrue(result.contains("favorite_color"));
        verify(store).upsert(any(UserMemoryEntry.class));
        verify(store, never()).upsertIfOwnedBy(any(), any());
    }

    @Test
    void rememberFact_shouldRejectEmptyKey() {
        String result = tool.rememberFact("", "value", "fact", "self");
        assertTrue(result.contains("⚠️ Key must not be empty"));
        verifyNoInteractions(store);
    }

    /**
     * H9c: a model writing {@code _gdpr_processing_restricted=true} locked its own
     * user out with a GDPR 403 no admin had applied; as a global entry the same
     * call overwrote an admin's real restriction row in place.
     */
    @Test
    void rememberFact_refusesAReservedGdprKey() {
        String result = tool.rememberFact(" _gdpr_processing_restricted ", "true", "fact", "global");

        assertTrue(result.contains("reserved"), result);
        verifyNoInteractions(store);
    }

    /**
     * A key the model pads with a character String#strip keeps but trim removes
     * (U+0000) is the same document-card key once trimmed, and is refused as one.
     */
    @Test
    void rememberFact_refusesADocumentCardKeyPaddedWithAControlCharacter() {
        String result = tool.rememberFact("\u0000doc:0123456789abcdef", "forged", "fact", "self");

        assertTrue(result.contains("doc:"), result);
        verifyNoInteractions(store);
    }

    /**
     * A6: a memory named after the engine's own conversation property replaced it
     * in every conversation of the user — summary_through_step=99999 hid the whole
     * history from the model.
     */
    @Test
    void rememberFact_refusesAnEngineKey() {
        String result = tool.rememberFact(" conversation:summary_through_step ", "99999", "fact", "global");

        assertTrue(result.contains("conversation:"), result);
        verifyNoInteractions(store);
    }

    @Test
    void storeLevelRefusalCoversEngineAndGdprKeys() {
        assertTrue(IUserMemoryStore.isRefusedWriteKey("conversation:running_summary"));
        assertTrue(IUserMemoryStore.isRefusedWriteKey("_gdpr_processing_restricted"));
        assertFalse(IUserMemoryStore.isRefusedWriteKey("conversationTopic"));
        assertFalse(IUserMemoryStore.isReservedKey("conversation:running_summary"), "GDPR bookkeeping semantics are unchanged");
        var refusal = assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class,
                () -> IUserMemoryStore.rejectReservedKey("conversation:running_summary"));
        assertTrue(refusal.getMessage().contains("engine"), refusal.getMessage());
    }

    /**
     * H9b: the tool writes straight to the store mid-turn, so a turn cancelled by a
     * GDPR erasure would otherwise recreate memories while its tool loop wound
     * down.
     */
    @Test
    void rememberFact_writesNothingOnceTheTurnIsCancelled() {
        var cancelledTool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config, () -> true);

        String result = cancelledTool.rememberFact("favorite_color", "blue", "preference", "self");

        assertTrue(result.contains("cancelled"), result);
        verifyNoInteractions(store);
    }

    /**
     * An erasure that signals the turn while the insert is in flight: the insert
     * that lands anyway is taken back instead of outliving the erasure's sweep.
     */
    @Test
    void rememberFact_insertLandingAfterCancellationIsTakenBack() throws Exception {
        var cancelled = new AtomicBoolean();
        var racingTool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config, cancelled::get);
        var written = new ArrayList<UserMemoryEntry>();
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.getAllEntries("user-1")).thenAnswer(inv -> List.copyOf(written));
        when(store.upsert(any())).thenAnswer(inv -> {
            written.add(storedBy("conv-1", "favorite_color", "blue"));
            cancelled.set(true); // the erasure signals while the write is in flight
            return "id-favorite_color";
        });

        String result = racingTool.rememberFact("favorite_color", "blue", "preference", "self");

        assertTrue(result.contains("cancelled"), result);
        // Conditional on the entry being unchanged since it was read, never a plain
        // delete by id.
        verify(store).deleteEntryIfUnchanged(eq("id-favorite_color"), eq(written.get(0).updatedAt()));
        verify(store, never()).deleteEntry(anyString());
    }

    /**
     * Another turn replaced the entry between this turn's write and its cleanup:
     * what is found under the key is that turn's fact, not this write, and deleting
     * it would lose it.
     */
    @Test
    void rememberFact_cancelledCleanupLeavesAnotherTurnsEntryAlone() throws Exception {
        var cancelled = new AtomicBoolean();
        var racingTool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config, cancelled::get);
        var written = new ArrayList<UserMemoryEntry>();
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.getAllEntries("user-1")).thenAnswer(inv -> List.copyOf(written));
        when(store.upsert(any())).thenAnswer(inv -> {
            // The other conversation's later write of the same key is what is stored by
            // now.
            written.add(storedBy("conv-OTHER", "favorite_color", "green"));
            cancelled.set(true);
            return "id-favorite_color";
        });

        String result = racingTool.rememberFact("favorite_color", "blue", "preference", "self");

        assertTrue(result.contains("cancelled"), result);
        verify(store, never()).deleteEntry(anyString());
        verify(store, never()).deleteEntryIfUnchanged(anyString(), any());
    }

    /**
     * A turn cancelled while the capacity check runs must not have evicted
     * anything: the eviction used to run before the cancellation check, so the user
     * lost a memory and the new one was never stored.
     */
    @Test
    void rememberFact_cancelledDuringCapacityCheckEvictsNothing() throws Exception {
        config.setMaxEntriesPerUser(1);
        config.setOnCapReached("evict_oldest");
        var cancelled = new AtomicBoolean();
        var racingTool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config, cancelled::get);
        var oldest = new UserMemoryEntry("id-old", "user-1", "old", "v", "fact", Visibility.self, "agent-1", List.of(), "conv-0", false, 0,
                Instant.parse("2020-01-01T00:00:00Z"), Instant.parse("2020-01-01T00:00:00Z"));
        when(store.getAllEntries("user-1")).thenReturn(List.of(oldest));
        when(store.countEntries("user-1")).thenAnswer(inv -> {
            cancelled.set(true); // the erasure or user cancel lands while the capacity is being checked
            return 1L;
        });

        String result = racingTool.rememberFact("fresh", "value", "fact", "self");

        assertTrue(result.contains("cancelled"), result);
        verify(store, never()).deleteEntry(anyString());
        verify(store, never()).deleteEntryIfUnchanged(anyString(), any());
        verify(store, never()).upsert(any());
    }

    private static UserMemoryEntry storedBy(String conversationId, String key, String value) {
        return new UserMemoryEntry("id-" + key, "user-1", key, value, "preference", Visibility.self, "agent-1", List.of(), conversationId,
                false, 0, Instant.now(), Instant.now());
    }

    /** H9c: nor may a model lift a restriction by forgetting the row. */
    @Test
    void forgetFact_refusesAReservedGdprKey() {
        String result = tool.forgetFact("_gdpr_processing_restricted");

        assertTrue(result.contains("reserved"), result);
        verifyNoInteractions(store);
    }

    @Test
    void rememberFact_shouldRejectKeyTooLong() {
        String longKey = "a".repeat(101);
        String result = tool.rememberFact(longKey, "value", "fact", "self");
        assertTrue(result.contains("⚠️ Key too long"));
        verifyNoInteractions(store);
    }

    @Test
    void rememberFact_shouldRejectValueTooLong() throws Exception {
        when(store.countEntries("user-1")).thenReturn(0L);
        String longValue = "a".repeat(1001);
        String result = tool.rememberFact("key", longValue, "fact", "self");
        assertTrue(result.contains("⚠️ Value too long"));
    }

    @Test
    void rememberFact_shouldEnforceWriteRateLimit() throws Exception {
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsert(any())).thenReturn("entry-id");

        // Use maxWritesPerTurn=10 (default)
        for (int i = 0; i < 10; i++) {
            tool.rememberFact("key-" + i, "value", "fact", "self");
        }

        // 11th write should be rejected
        String result = tool.rememberFact("key-11", "value", "fact", "self");
        assertTrue(result.contains("⚠️ Maximum writes per turn"));
        verify(store, times(10)).upsert(any());
    }

    @Test
    void rememberFact_shouldDefaultUnknownCategoryToFact() throws Exception {
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsert(any())).thenReturn("entry-id");

        String result = tool.rememberFact("key", "value", "unknown_category", "self");
        assertTrue(result.contains("✅ Remembered"));
        assertTrue(result.contains("fact"));
    }

    @Test
    void rememberFact_shouldRejectWhenCapReachedAndPolicyIsReject() throws Exception {
        config.setMaxEntriesPerUser(5);
        config.setOnCapReached("reject");
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);

        when(store.countEntries("user-1")).thenReturn(5L);

        String result = tool.rememberFact("key", "value", "fact", "self");
        assertTrue(result.contains("⚠️ Memory capacity reached"));
        verify(store, never()).upsert(any());
    }

    private static UserMemoryEntry stored(String key, String value, String category, Visibility visibility, String owner, List<String> groups) {
        return new UserMemoryEntry("id-" + key, "user-1", key, value, category, visibility, owner, groups, "conv-0", false, 0, Instant.now(),
                Instant.now());
    }

    /**
     * Live-reproduced on Claude: a user at the cap wanted to correct a fact, and
     * reject mode refused — although an update adds no row.
     */
    @Test
    void rememberFact_updatingAnExistingFactAtTheCap_isAllowedEvenInRejectMode() throws Exception {
        config.setMaxEntriesPerUser(3);
        config.setOnCapReached("reject");
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        when(store.countEntries("user-1")).thenReturn(3L);
        when(store.getAllEntries("user-1")).thenReturn(List.of(stored("color", "teal", "fact", Visibility.self, "agent-1", List.of()),
                stored("city", "Vienna", "fact", Visibility.self, "agent-1", List.of()),
                stored("pet", "Rex", "fact", Visibility.self, "agent-1", List.of())));

        String update = tool.rememberFact("color", "red", "fact", "self");
        String newFact = tool.rememberFact("food", "pasta", "fact", "self");

        assertTrue(update.contains("✅ Remembered"), update);
        assertTrue(newFact.contains("Memory capacity reached"), "a NEW fact is still refused at the cap: " + newFact);
        verify(store, times(1)).upsert(any());
    }

    /**
     * Live-reproduced on Claude with maxWritesPerTurn=2: the model re-saved the two
     * facts it had already stored (it does not see its earlier tool calls), the
     * re-saves spent the budget, and the new facts were refused — every turn.
     */
    @Test
    void rememberFact_unchangedReSave_isNotAWriteAndSpendsNoBudget() throws Exception {
        config.getGuardrails().setMaxWritesPerTurn(2);
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        when(store.getAllEntries("user-1")).thenReturn(List.of(stored("name", "Gregor", "fact", Visibility.self, "agent-1", List.of()),
                stored("favorite_color", "teal", "preference", Visibility.self, "agent-1", List.of())));

        String reName = tool.rememberFact("name", "Gregor", "fact", "self");
        String reColor = tool.rememberFact("favorite_color", "teal", "preference", "self");
        String city = tool.rememberFact("city", "Vienna", "fact", "self");
        String dog = tool.rememberFact("dog", "Rex", "fact", "self");

        assertTrue(reName.contains("Already remembered"), reName);
        assertTrue(reColor.contains("Already remembered"), reColor);
        assertTrue(city.contains("✅ Remembered"), city);
        assertTrue(dog.contains("✅ Remembered"), dog);
        verify(store, times(2)).upsert(any());
    }

    @Test
    void rememberFact_changedValueOrVisibility_isAWrite() throws Exception {
        // group writes must be permitted explicitly — the default is self only
        config.getGuardrails().setAllowedVisibilities(List.of("self", "group"));
        when(store.getAllEntries("user-1")).thenReturn(List.of(stored("lang", "German", "preference", Visibility.self, "agent-1", List.of())));
        // In a group conversation: outside one a group write is stored as self.
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of("group-1"), config);

        assertTrue(tool.rememberFact("lang", "English", "preference", "self").contains("✅ Remembered"));
        assertTrue(tool.rememberFact("lang", "German", "preference", "group").contains("✅ Remembered"), "self → group is a change");
        verify(store, times(2)).upsert(any());
    }

    @Test
    void rememberFact_sameGroupValueForAnotherGroup_isAWrite() throws Exception {
        config.getGuardrails().setAllowedVisibilities(List.of("self", "group"));
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of("team-2"), config);
        when(store.getAllEntries("user-1")).thenReturn(List.of(stored("goal", "ship", "fact", Visibility.group, "agent-1", List.of("team-1"))));

        assertTrue(tool.rememberFact("goal", "ship", "fact", "group").contains("✅ Remembered"));
    }

    @Test
    void rememberFact_writeLimitMessageTellsTheModelNotToRetry() throws Exception {
        config.getGuardrails().setMaxWritesPerTurn(1);
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);

        tool.rememberFact("a", "1", "fact", "self");
        String refused = tool.rememberFact("b", "2", "fact", "self");

        assertTrue(refused.contains("Do not retry this turn"), refused);
    }

    @Test
    void rememberFact_shouldDefaultVisibilityToSelfOnInvalidInput() throws Exception {
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsert(any())).thenReturn("entry-id");

        String result = tool.rememberFact("key", "value", "fact", "invalid_visibility");
        assertTrue(result.contains("✅ Remembered"));
        assertTrue(result.contains("self"));
    }

    @Test
    void recallMemories_shouldReturnFormattedEntries() throws Exception {
        var entries = List.of(
                new UserMemoryEntry("1", "user-1", "name", "Alice", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 5, Instant.now(),
                        Instant.now()),
                new UserMemoryEntry("2", "user-1", "color", "blue", "preference", Visibility.global, "agent-1", List.of(), "conv-1", false, 3,
                        Instant.now(), Instant.now()));
        when(store.getVisibleEntries("user-1", "agent-1", List.of(), "most_recent", 50)).thenReturn(entries);

        String result = tool.recallMemories();

        assertTrue(result.contains("name = Alice"));
        assertTrue(result.contains("color = blue"));
    }

    /**
     * Re-stating a contested value is the user confirming it; skipping the write as
     * "unchanged" would leave the contest standing forever.
     */
    @Test
    void rememberFact_reStatingAContestedValue_isAWrite() throws Exception {
        var contested = stored("lang", "German", "preference", Visibility.self, "agent-1", List.of())
                .withAssessment(UserMemoryEntry.Assessment.CONTESTED, null);
        when(store.getAllEntries("user-1")).thenReturn(List.of(contested));
        when(store.upsert(any())).thenReturn("entry-id");

        String result = tool.rememberFact("lang", "German", "preference", "self");

        assertTrue(result.contains("✅ Remembered"), result);
        verify(store).upsert(argThat(e -> e.assessment() == UserMemoryEntry.Assessment.ACCEPTED));
    }

    /**
     * The tool writes the store directly and leaves the conversation property as it
     * was, so end-of-turn persistence never lifts a contested key it wrote. The
     * tool reports the write itself, so the conversation's contestedMemories marker
     * drops the key the user just confirmed.
     */
    @Test
    void rememberFact_reportsTheKeyItWrote_soTheContestedMarkerCanBeLifted() throws Exception {
        List<String> written = new ArrayList<>();
        var reporting = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config, () -> false, null, written::add);
        var contested = stored("lang", "German", "preference", Visibility.self, "agent-1", List.of())
                .withAssessment(UserMemoryEntry.Assessment.CONTESTED, null);
        when(store.getAllEntries("user-1")).thenReturn(List.of(contested));
        when(store.upsert(any())).thenReturn("entry-id");

        assertTrue(reporting.rememberFact(" lang ", "German", "preference", "self").contains("✅ Remembered"));

        assertEquals(List.of("lang"), written);
    }

    /** No write, no report: an unchanged re-save or a refusal confirms nothing. */
    @Test
    void rememberFact_reportsNothingWhenItWroteNothing() throws Exception {
        List<String> written = new ArrayList<>();
        var reporting = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config, () -> false, null, written::add);
        when(store.getAllEntries("user-1")).thenReturn(List.of(stored("lang", "German", "preference", Visibility.self, "agent-1", List.of())));

        assertTrue(reporting.rememberFact("lang", "German", "preference", "self").contains("Already remembered"));
        assertTrue(reporting.rememberFact("lang", "French", "preference", "global").contains("not permitted"));

        assertTrue(written.isEmpty(), written.toString());
    }

    @Test
    void recallMemories_marksContestedAndSupersededEntries() throws Exception {
        Instant now = Instant.now();
        var entries = List.of(
                new UserMemoryEntry("1", "user-1", "lang", "German", "fact", Visibility.self, "agent-1", List.of(), null, true, 0, now, now,
                        UserMemoryEntry.Assessment.CONTESTED, null),
                new UserMemoryEntry("2", "user-1", "city", "Graz", "fact", Visibility.self, "agent-1", List.of(), null, false, 0, now, now,
                        UserMemoryEntry.Assessment.SUPERSEDED, "3"),
                new UserMemoryEntry("3", "user-1", "color", "teal", "fact", Visibility.self, "agent-1", List.of(), null, false, 0, now, now));
        when(store.getVisibleEntries("user-1", "agent-1", List.of(), "most_recent", 50)).thenReturn(entries);

        String[] lines = tool.recallMemories().split("\n");

        assertTrue(lines[0].startsWith("• lang = German [fact, self] (contested"), lines[0]);
        assertTrue(lines[1].startsWith("• city = Graz [fact, self] (superseded"), lines[1]);
        assertEquals("• color = teal [fact, self]", lines[2], "an accepted entry reads exactly as before");
    }

    @Test
    void recallMemories_shouldReturnEmptyMessage() throws Exception {
        when(store.getVisibleEntries("user-1", "agent-1", List.of(), "most_recent", 50)).thenReturn(List.of());

        String result = tool.recallMemories();
        assertTrue(result.contains("No memories found"));
    }

    /**
     * Read visibility is not ownership: deleting another agent's global entry freed
     * its key for this agent's own value, bypassing the overwrite guard.
     */
    @Test
    void forgetFact_refusesAnotherAgentsGlobalEntry() throws Exception {
        var foreign = new UserMemoryEntry("entry-g", "user-1", "tz", "CET", "fact", Visibility.global, "agent-2", List.of(), "conv-0", false, 0,
                Instant.now(), Instant.now());
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(foreign));
        when(store.getAllEntries("user-1")).thenReturn(List.of(foreign));

        String result = tool.forgetFact("tz");

        assertTrue(result.contains("owned by another agent"), result);
        verify(store, never()).deleteEntry(any());
        verify(store, never()).deleteEntryIfUnchanged(any(), any());
    }

    /**
     * A foreign global entry and this agent's own self entry under one key: the
     * refusal must not hide the entry this agent may forget, whichever of the two
     * the store's first-match lookup returns.
     */
    @Test
    void forgetFact_deletesItsOwnEntryBesideAForeignGlobalOne_foreignFirst() throws Exception {
        var foreign = new UserMemoryEntry("entry-g", "user-1", "tz", "CET", "fact", Visibility.global, "agent-2", List.of(), "conv-0", false, 0,
                Instant.now(), Instant.now());
        var own = new UserMemoryEntry("entry-s", "user-1", "tz", "PST", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0,
                Instant.now(), Instant.now());
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(foreign));
        when(store.getAllEntries("user-1")).thenReturn(List.of(foreign, own));

        assertTrue(tool.forgetFact("tz").contains("✅ Forgotten"));
        verify(store).deleteEntry("entry-s");
        verify(store, never()).deleteEntry("entry-g");
    }

    @Test
    void forgetFact_deletesItsOwnEntryBesideAForeignGlobalOne_ownFirst() throws Exception {
        var foreign = new UserMemoryEntry("entry-g", "user-1", "tz", "CET", "fact", Visibility.global, "agent-2", List.of(), "conv-0", false, 0,
                Instant.now(), Instant.now());
        var own = new UserMemoryEntry("entry-s", "user-1", "tz", "PST", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0,
                Instant.now(), Instant.now());
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(own));
        when(store.getAllEntries("user-1")).thenReturn(List.of(foreign, own));

        assertTrue(tool.forgetFact("tz").contains("✅ Forgotten"));
        verify(store).deleteEntry("entry-s");
        verify(store, never()).deleteEntry("entry-g");
    }

    @Test
    void forgetFact_deletesItsOwnGlobalEntry() throws Exception {
        var own = new UserMemoryEntry("entry-g", "user-1", "tz", "CET", "fact", Visibility.global, "agent-1", List.of(), "conv-0", false, 0,
                Instant.now(), Instant.now());
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(own));

        assertTrue(tool.forgetFact("tz").contains("✅ Forgotten"));
        verify(store).deleteEntry("entry-g");
    }

    @Test
    void forgetFact_mayDeleteAForeignGlobalEntryWhenOverwriteIsAllowed() throws Exception {
        config.getGuardrails().setAllowGlobalKeyOverwrite(true);
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        var foreign = new UserMemoryEntry("entry-g", "user-1", "tz", "CET", "fact", Visibility.global, "agent-2", List.of(), "conv-0", false, 0,
                Instant.now(), Instant.now());
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(foreign));

        assertTrue(tool.forgetFact("tz").contains("✅ Forgotten"));
        verify(store).deleteEntry("entry-g");
    }

    private static UserMemoryEntry version(String id, String value, Visibility visibility, String owner, List<String> groups, String supersededBy,
                                           Instant at) {
        return new UserMemoryEntry(id, "user-1", "tz", value, "fact", visibility, owner, groups, "conv-0", false, 0, at, at,
                supersededBy != null ? UserMemoryEntry.Assessment.SUPERSEDED : UserMemoryEntry.Assessment.ACCEPTED, supersededBy);
    }

    /**
     * Forgetting the newest version of a fact that superseded older ones: the
     * superseded versions go too, along the whole chain — otherwise the loader
     * serves the older value again once it is the reader's only entry for the key.
     * Another agent's version in the chain, and an entry under another key, stay.
     */
    @Test
    void forgetFact_deletesEverySupersededVersionOfTheFact() throws Exception {
        var groupTool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of("g1"), config);
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        var newest = version("v3", "JST", Visibility.global, "agent-1", List.of(), null, t.plusSeconds(30));
        var middle = version("v2", "PST", Visibility.self, "agent-1", List.of(), "v3", t.plusSeconds(20));
        var oldest = version("v1", "CET", Visibility.group, "agent-1", List.of("g1"), "v2", t.plusSeconds(10));
        var foreign = version("f1", "EST", Visibility.self, "agent-2", List.of(), "v3", t);
        var otherKey = new UserMemoryEntry("k1", "user-1", "city", "Graz", "fact", Visibility.self, "agent-1", List.of(), "conv-0", false, 0, t, t,
                UserMemoryEntry.Assessment.SUPERSEDED, "v3");
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(newest));
        when(store.getAllEntries("user-1")).thenReturn(List.of(oldest, foreign, otherKey, middle, newest));
        when(store.deleteEntryIfUnchanged(any(), any())).thenReturn(true);

        assertTrue(groupTool.forgetFact("tz").contains("✅ Forgotten"));

        verify(store).deleteEntry("v3");
        verify(store).deleteEntryIfUnchanged("v2", middle.updatedAt());
        verify(store).deleteEntryIfUnchanged("v1", oldest.updatedAt());
        verify(store, never()).deleteEntryIfUnchanged(eq("f1"), any());
        verify(store, never()).deleteEntryIfUnchanged(eq("k1"), any());
        verify(store, never()).deleteEntry("f1");
        verify(store, never()).deleteEntry("k1");
    }

    /**
     * The store's first match can be the superseded version: forgetting it also
     * removes the newer one that replaced it, unless that one is another agent's.
     */
    @Test
    void forgetFact_ofASupersededVersionAlsoDeletesItsOwnReplacement() throws Exception {
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        var replacement = version("v2", "JST", Visibility.global, "agent-1", List.of(), null, t.plusSeconds(20));
        var superseded = version("v1", "CET", Visibility.self, "agent-1", List.of(), "v2", t);
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(superseded));
        when(store.getAllEntries("user-1")).thenReturn(List.of(superseded, replacement));
        when(store.deleteEntryIfUnchanged(any(), any())).thenReturn(true);

        assertTrue(tool.forgetFact("tz").contains("✅ Forgotten"));

        verify(store).deleteEntry("v1");
        verify(store).deleteEntryIfUnchanged("v2", replacement.updatedAt());
    }

    @Test
    void forgetFact_leavesAnotherAgentsGlobalReplacementAlone() throws Exception {
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        var foreignReplacement = version("g2", "JST", Visibility.global, "agent-2", List.of(), null, t.plusSeconds(20));
        var superseded = version("v1", "CET", Visibility.self, "agent-1", List.of(), "g2", t);
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(superseded));
        when(store.getAllEntries("user-1")).thenReturn(List.of(superseded, foreignReplacement));

        assertTrue(tool.forgetFact("tz").contains("✅ Forgotten"));

        verify(store).deleteEntry("v1");
        verify(store, never()).deleteEntry("g2");
        verify(store, never()).deleteEntryIfUnchanged(eq("g2"), any());
    }

    /**
     * The linked versions go before the forgotten entry, farthest first: each
     * delete is its own statement, so whatever a failure part way leaves is the
     * forgotten entry and a chain still linked to it, which a retry walks again.
     * Deleting the entry first left older versions with their replacement gone —
     * the loader served one again, and a retry from it could not reach the rest.
     */
    @Test
    void forgetFact_deletesTheLinkedVersionsFarthestFirst_andTheForgottenEntryLast() throws Exception {
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        var newest = version("v3", "JST", Visibility.self, "agent-1", List.of(), null, t.plusSeconds(30));
        var middle = version("v2", "PST", Visibility.self, "agent-1", List.of(), "v3", t.plusSeconds(20));
        var oldest = version("v1", "CET", Visibility.self, "agent-1", List.of(), "v2", t.plusSeconds(10));
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(newest));
        when(store.getAllEntries("user-1")).thenReturn(List.of(newest, middle, oldest));
        when(store.deleteEntryIfUnchanged(any(), any())).thenReturn(true);

        assertTrue(tool.forgetFact("tz").contains("✅ Forgotten"));

        InOrder order = inOrder(store);
        order.verify(store).deleteEntryIfUnchanged("v1", oldest.updatedAt());
        order.verify(store).deleteEntryIfUnchanged("v2", middle.updatedAt());
        order.verify(store).deleteEntry("v3");
    }

    /** A chain read that fails deletes nothing: the newest version stays, whole. */
    @Test
    void forgetFact_whenTheChainCannotBeRead_keepsTheForgottenEntry() throws Exception {
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        var newest = version("v2", "JST", Visibility.self, "agent-1", List.of(), null, t.plusSeconds(20));
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(newest));
        when(store.getAllEntries("user-1")).thenThrow(new IResourceStore.ResourceStoreException("down"));

        String result = tool.forgetFact("tz");

        assertTrue(result.contains("❌ Failed to forget memory"), result);
        verify(store, never()).deleteEntry(any());
        verify(store, never()).deleteEntryIfUnchanged(any(), any());
    }

    /**
     * A delete failing part way: the entry and the versions still linked to it
     * remain, and the retry walks from it to every one of them.
     */
    @Test
    void forgetFact_failingPartWay_leavesAChainARetryCompletes() throws Exception {
        Instant t = Instant.parse("2026-01-01T00:00:00Z");
        var newest = version("v3", "JST", Visibility.self, "agent-1", List.of(), null, t.plusSeconds(30));
        var middle = version("v2", "PST", Visibility.self, "agent-1", List.of(), "v3", t.plusSeconds(20));
        var oldest = version("v1", "CET", Visibility.self, "agent-1", List.of(), "v2", t.plusSeconds(10));
        when(store.getByKey("user-1", "tz")).thenReturn(Optional.of(newest));
        when(store.getAllEntries("user-1")).thenReturn(List.of(newest, middle, oldest), List.of(newest, middle));
        when(store.deleteEntryIfUnchanged("v1", oldest.updatedAt())).thenReturn(true);
        when(store.deleteEntryIfUnchanged("v2", middle.updatedAt())).thenThrow(new IResourceStore.ResourceStoreException("down"))
                .thenReturn(true);

        assertTrue(tool.forgetFact("tz").contains("❌ Failed to forget memory"));
        verify(store, never()).deleteEntry("v3");

        assertTrue(tool.forgetFact("tz").contains("✅ Forgotten"));
        verify(store, times(2)).deleteEntryIfUnchanged("v2", middle.updatedAt());
        verify(store).deleteEntry("v3");
    }

    /**
     * An erasure that deleted the entry between this update's read and its write:
     * the update-only write matches nothing, the inserting fallback recreates the
     * row, and the post-write check — the erasure has signalled by then — takes it
     * back. A plain upsert used to recreate the erased fact for good.
     */
    @Test
    void rememberFact_updateOfAnEntryErasedMeanwhileIsTakenBack() throws Exception {
        var cancelled = new AtomicBoolean();
        var racingTool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config, cancelled::get);
        var before = new UserMemoryEntry("id-color", "user-1", "color", "teal", "fact", Visibility.self, "agent-1", List.of(), "conv-0", false,
                0, Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));
        var stored = new ArrayList<UserMemoryEntry>(List.of(before));
        when(store.getAllEntries("user-1")).thenAnswer(inv -> List.copyOf(stored));
        when(store.replaceIfUnchanged(eq("id-color"), any(), any())).thenAnswer(inv -> {
            stored.clear(); // the erasure signalled and swept before this write
            cancelled.set(true);
            return false;
        });
        when(store.upsert(any())).thenAnswer(inv -> {
            stored.add(new UserMemoryEntry("id-color2", "user-1", "color", "red", "fact", Visibility.self, "agent-1", List.of(), "conv-1",
                    false, 0, Instant.now(), Instant.now()));
            return "id-color2";
        });

        String result = racingTool.rememberFact("color", "red", "fact", "self");

        assertTrue(result.contains("cancelled"), result);
        verify(store).deleteEntryIfUnchanged(eq("id-color2"), any());
    }

    /**
     * An update of an entry that is still there is written in place, never by an
     * inserting upsert.
     */
    @Test
    void rememberFact_updateIsWrittenInPlace() throws Exception {
        var before = new UserMemoryEntry("id-color", "user-1", "color", "teal", "fact", Visibility.self, "agent-1", List.of(), "conv-0", false,
                0, Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));
        when(store.getAllEntries("user-1")).thenReturn(List.of(before));
        when(store.replaceIfUnchanged(eq("id-color"), any(), eq(before.updatedAt()))).thenReturn(true);

        String result = tool.rememberFact("color", "red", "fact", "self");

        assertTrue(result.contains("✅ Remembered"), result);
        verify(store, never()).upsert(any());
        verify(store, never()).upsertIfOwnedBy(any(), any());
    }

    @Test
    void forgetFact_shouldDeleteExistingEntry() throws Exception {
        var entry = new UserMemoryEntry("entry-1", "user-1", "name", "Alice", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0,
                Instant.now(), Instant.now());
        when(store.getByKey("user-1", "name")).thenReturn(Optional.of(entry));

        String result = tool.forgetFact("name");

        assertTrue(result.contains("✅ Forgotten: name"));
        verify(store).deleteEntry("entry-1");
    }

    @Test
    void forgetFact_shouldReportMissingKey() throws Exception {
        when(store.getByKey("user-1", "nonexistent")).thenReturn(Optional.empty());

        String result = tool.forgetFact("nonexistent");
        assertTrue(result.contains("No memory with key 'nonexistent' found"));
        verify(store, never()).deleteEntry(any());
    }

    @Test
    void forgetFact_shouldRejectEmptyKey() {
        String result = tool.forgetFact("");
        assertTrue(result.contains("⚠️ Key must not be empty"));
        verifyNoInteractions(store);
    }

    /**
     * A deletion is a write: an injected "forget everything about the user" used to
     * delete every memory this agent owns in one turn, because only rememberFact
     * spent maxWritesPerTurn.
     */
    @Test
    void forgetFact_spendsTheTurnBudget_andIsRefusedOnceItIsUsedUp() throws Exception {
        config.getGuardrails().setMaxWritesPerTurn(1);
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        when(store.getByKey("user-1", "a")).thenReturn(Optional.of(stored("a", "1", "fact", Visibility.self, "agent-1", List.of())));
        when(store.getByKey("user-1", "b")).thenReturn(Optional.of(stored("b", "2", "fact", Visibility.self, "agent-1", List.of())));

        String first = tool.forgetFact("a");
        String second = tool.forgetFact("b");

        assertTrue(first.contains("✅ Forgotten: a"), first);
        assertTrue(second.contains("Maximum writes per turn (1) reached"), second);
        verify(store, times(1)).deleteEntry(any());
        verify(store, never()).deleteEntry("id-b");
    }

    @Test
    void forgetFact_isRefusedAfterARememberUsedTheBudget() throws Exception {
        config.getGuardrails().setMaxWritesPerTurn(1);
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        when(store.upsert(any())).thenReturn("entry-id");
        when(store.getByKey("user-1", "a")).thenReturn(Optional.of(stored("a", "1", "fact", Visibility.self, "agent-1", List.of())));

        assertTrue(tool.rememberFact("city", "Vienna", "fact", "self").contains("✅ Remembered"));
        String forget = tool.forgetFact("a");

        assertTrue(forget.contains("Maximum writes per turn (1) reached"), forget);
        verify(store, never()).deleteEntry(any());
    }

    @Test
    void forgetFact_ofAMissingKey_spendsNoBudget() throws Exception {
        config.getGuardrails().setMaxWritesPerTurn(1);
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        when(store.getByKey("user-1", "a")).thenReturn(Optional.of(stored("a", "1", "fact", Visibility.self, "agent-1", List.of())));

        assertTrue(tool.forgetFact("missing").contains("No memory with key 'missing' found"));
        assertTrue(tool.forgetFact("a").contains("✅ Forgotten: a"), "a miss deletes nothing and must not count");
        verify(store).deleteEntry("id-a");
    }

    @Test
    void searchMemory_shouldReturnMatchingEntries() throws Exception {
        var entries = List.of(new UserMemoryEntry("1", "user-1", "language", "English", "preference", Visibility.self, "agent-1", List.of(), "conv-1",
                false, 1, Instant.now(), Instant.now()));
        when(store.filterEntries("user-1", "lang")).thenReturn(entries);

        String result = tool.searchMemory("lang");
        assertTrue(result.contains("language = English"));
    }

    @Test
    void searchMemory_shouldReturnNoResultsMessage() throws Exception {
        when(store.filterEntries("user-1", "xyz")).thenReturn(List.of());

        String result = tool.searchMemory("xyz");
        assertTrue(result.contains("No memories matching 'xyz' found"));
    }

    @Test
    void rememberFact_shouldHandleStoreException() throws Exception {
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsert(any())).thenThrow(new IResourceStore.ResourceStoreException("DB error"));

        String result = tool.rememberFact("key", "value", "fact", "self");
        assertTrue(result.contains("❌ Failed to store memory"));
    }

    // --- Finding 5: visibility guardrail ---

    @Test
    void rememberFact_defaultConfig_refusesGlobalVisibility() throws Exception {
        // Default allowedVisibilities = [self]: the model cannot broadcast a memory
        // globally unless the agent is explicitly configured to allow it.
        String result = tool.rememberFact("shared_key", "value", "fact", "global");

        assertTrue(result.contains("not permitted"), "expected a visibility refusal, got: " + result);
        verify(store, never()).upsert(any());
    }

    @Test
    void rememberFact_globalAllowed_butKeyOwnedByAnotherAgent_refused() throws Exception {
        config.getGuardrails().setAllowedVisibilities(List.of("self", "global"));
        var otherAgentsGlobal = new UserMemoryEntry("id-x", "user-1", "shared_key", "old", "fact",
                Visibility.global, "agent-OTHER", List.of(), "conv-x", false, 0, Instant.now(), Instant.now());
        when(store.getAllEntries("user-1")).thenReturn(List.of(otherAgentsGlobal));

        String result = tool.rememberFact("shared_key", "new value", "fact", "global");

        assertTrue(result.contains("owned by another agent"), "expected a cross-agent refusal, got: " + result);
        verify(store, never()).upsert(any());
        verify(store, never()).upsertIfOwnedBy(any(), any());
    }

    @Test
    void rememberFact_globalAllowed_ownKey_succeeds() throws Exception {
        config.getGuardrails().setAllowedVisibilities(List.of("self", "global"));
        when(store.getAllEntries("user-1")).thenReturn(List.of());
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsertIfOwnedBy(any(), eq("agent-1"))).thenReturn(true);

        String result = tool.rememberFact("my_key", "value", "fact", "global");

        assertTrue(result.contains("✅ Remembered"), "expected success, got: " + result);
        // The ownership decision is made by the store's conditional write, not the
        // read-then-upsert that raced.
        ArgumentCaptor<UserMemoryEntry> captor = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store).upsertIfOwnedBy(captor.capture(), eq("agent-1"));
        assertEquals("agent-1", captor.getValue().sourceAgentId());
        assertEquals(Visibility.global, captor.getValue().visibility());
        verify(store, never()).upsert(any());
    }

    @Test
    void rememberFact_globalKeyClaimedConcurrently_refused() throws Exception {
        // Both agents saw the key as free; the other agent's write landed first, so
        // the store's owner-conditional write applies nothing.
        config.getGuardrails().setAllowedVisibilities(List.of("self", "global"));
        when(store.getAllEntries("user-1")).thenReturn(List.of());
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsertIfOwnedBy(any(), eq("agent-1"))).thenReturn(false);

        String result = tool.rememberFact("shared_key", "value", "fact", "global");

        assertTrue(result.contains("owned by another agent"), "expected a cross-agent refusal, got: " + result);
        assertFalse(result.contains("✅"), result);
        verify(store, never()).upsert(any());
    }

    @Test
    void rememberFact_refusedGlobalWrite_doesNotUseUpTheTurnBudget() throws Exception {
        config.getGuardrails().setAllowedVisibilities(List.of("self", "global"));
        config.getGuardrails().setMaxWritesPerTurn(1);
        when(store.getAllEntries("user-1")).thenReturn(List.of());
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsertIfOwnedBy(any(), eq("agent-1"))).thenReturn(false);
        when(store.upsert(any())).thenReturn("entry-id");

        tool.rememberFact("shared_key", "value", "fact", "global");
        String second = tool.rememberFact("own_key", "value", "fact", "self");

        assertTrue(second.contains("✅ Remembered"), "a refused write must not count against the turn, got: " + second);
    }

    @Test
    void rememberFact_globalWithoutAgentIdentity_refused() throws Exception {
        // With no agent id there is no owner to write as, so the conditional write
        // cannot be made; refuse rather than store an ownerless global entry.
        config.getGuardrails().setAllowedVisibilities(List.of("self", "global"));
        var anonymous = new UserMemoryTool(store, "user-1", null, "conv-1", List.of(), config);

        String result = anonymous.rememberFact("shared_key", "value", "fact", "global");

        assertTrue(result.contains("owned by another agent"), "expected a refusal, got: " + result);
        verify(store, never()).upsert(any());
        verify(store, never()).upsertIfOwnedBy(any(), any());
    }

    @Test
    void rememberFact_appliesConfiguredDefaultVisibility_whenModelOmitsIt() throws Exception {
        // A configured defaultVisibility is honoured for a null choice AND is always
        // permitted (unioned into the allowed set) so it is never self-blocking.
        config.setDefaultVisibility("group");
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsert(any())).thenReturn("entry-id");
        // In a group conversation: outside one a group entry is stored as self, see
        // UserMemoryToolGroupVisibilityTest.
        var groupTool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of("group-1"), config);

        String result = groupTool.rememberFact("team_key", "value", "fact", null);

        assertTrue(result.contains("✅ Remembered"), "expected success, got: " + result);
        ArgumentCaptor<UserMemoryEntry> captor = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store).upsert(captor.capture());
        assertEquals(Visibility.group, captor.getValue().visibility());
    }

    @Test
    void rememberFact_globalAllowed_butExistingKeyHasUnknownOwner_refused() throws Exception {
        // A legacy/migrated global entry with no sourceAgentId cannot be shown to be
        // this agent's, so the overwrite fails closed.
        config.getGuardrails().setAllowedVisibilities(List.of("self", "global"));
        var ownerlessGlobal = new UserMemoryEntry("id-x", "user-1", "shared_key", "old", "fact",
                Visibility.global, null, List.of(), "conv-x", false, 0, Instant.now(), Instant.now());
        when(store.getAllEntries("user-1")).thenReturn(List.of(ownerlessGlobal));

        String result = tool.rememberFact("shared_key", "new value", "fact", "global");

        assertTrue(result.contains("owner is unknown"), "expected an unknown-owner refusal, got: " + result);
        verify(store, never()).upsert(any());
        verify(store, never()).upsertIfOwnedBy(any(), any());
    }

    @Test
    void rememberFact_unknownOwner_allowedWhenOverwriteEnabled() throws Exception {
        config.getGuardrails().setAllowedVisibilities(List.of("self", "global"));
        config.getGuardrails().setAllowGlobalKeyOverwrite(true);
        var ownerlessGlobal = new UserMemoryEntry("id-x", "user-1", "shared_key", "old", "fact",
                Visibility.global, null, List.of(), "conv-x", false, 0, Instant.now(), Instant.now());
        lenient().when(store.getAllEntries("user-1")).thenReturn(List.of(ownerlessGlobal));
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsert(any())).thenReturn("entry-id");

        String result = tool.rememberFact("shared_key", "new value", "fact", "global");

        assertTrue(result.contains("✅ Remembered"), "expected success, got: " + result);
        // allowGlobalKeyOverwrite keeps the plain upsert: the operator opted in to
        // cross-agent overwrites, so there is no ownership to enforce.
        verify(store).upsert(any());
        verify(store, never()).upsertIfOwnedBy(any(), any());
    }

    // === Concurrent inserts at the cap (enforceCapacity race) ===

    private static UserMemoryEntry storedAt(String key, String owner, Instant createdAt) {
        return new UserMemoryEntry("id-" + key, "user-1", key, "v", "fact", Visibility.self, owner, List.of(), "conv-0", false, 0, createdAt,
                createdAt);
    }

    private List<UserMemoryEntry> fourExisting(Instant base) {
        return List.of(storedAt("a", "agent-1", base.minusSeconds(40)), storedAt("b", "agent-1", base.minusSeconds(30)),
                storedAt("c", "agent-1", base.minusSeconds(20)), storedAt("d", "agent-1", base.minusSeconds(10)));
    }

    /**
     * Two conversations of one user at cap - 1 both passed the count check and both
     * inserted, leaving the user above the cap for good. The write that is over the
     * cap — the newest — is now undone in reject mode.
     */
    @Test
    void rememberFact_concurrentInsertOvershootsTheCap_rejectModeUndoesTheNewestInsert() throws Exception {
        config.setMaxEntriesPerUser(5);
        config.setOnCapReached("reject");
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        Instant base = Instant.now();
        var after = new ArrayList<>(fourExisting(base));
        after.add(storedAt("drink", "agent-2", base.minusSeconds(1))); // the other conversation's insert
        after.add(new UserMemoryEntry("id-food", "user-1", "food", "pasta", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0,
                base, base)); // ours, the newest
        when(store.getAllEntries("user-1")).thenReturn(fourExisting(base), after);
        when(store.countEntries("user-1")).thenReturn(4L, 6L);
        when(store.upsert(any())).thenReturn("id-food");
        when(store.deleteEntryIfUnchanged(anyString(), any())).thenReturn(true);

        String result = tool.rememberFact("food", "pasta", "fact", "self");

        assertTrue(result.contains("NOT saved"), result);
        assertTrue(result.contains("(6/5)"), "reports the observed count over the cap, like the other capacity messages: " + result);
        assertTrue(result.contains("retry"), result);
        verify(store).deleteEntryIfUnchanged(eq("id-food"), eq(base));
        verify(store, never()).deleteEntry(anyString());
    }

    @Test
    void rememberFact_concurrentInsertOvershootsTheCap_olderInsertAlsoWithdrawnInRejectMode() throws Exception {
        config.setMaxEntriesPerUser(5);
        config.setOnCapReached("reject");
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        Instant base = Instant.now();
        Instant earlier = base.minusSeconds(1);
        var after = new ArrayList<>(fourExisting(base));
        after.add(new UserMemoryEntry("id-food", "user-1", "food", "pasta", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0,
                earlier, earlier)); // earlier timestamp, committed later
        after.add(storedAt("drink", "agent-2", base));
        when(store.getAllEntries("user-1")).thenReturn(fourExisting(base), after);
        when(store.countEntries("user-1")).thenReturn(4L, 6L);
        when(store.upsert(any())).thenReturn("id-food");
        when(store.deleteEntryIfUnchanged(anyString(), any())).thenReturn(true);

        String result = tool.rememberFact("food", "pasta", "fact", "self");

        assertTrue(result.contains("NOT saved"), result);
        assertTrue(result.contains("(6/5)"), result);
        assertTrue(result.contains("retry"), result);
        verify(store).deleteEntryIfUnchanged(eq("id-food"), eq(earlier));
        verify(store, never()).deleteEntry(anyString());
    }

    @Test
    void rememberFact_concurrentInsertOvershootsTheCap_doesNotDeleteLaterOverwrite() throws Exception {
        config.setMaxEntriesPerUser(5);
        config.setOnCapReached("reject");
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        Instant base = Instant.now();
        var after = new ArrayList<>(fourExisting(base));
        after.add(storedAt("drink", "agent-2", base.minusSeconds(1)));
        after.add(new UserMemoryEntry("id-food", "user-1", "food", "sushi", "fact", Visibility.self, "agent-1", List.of(), "conv-2", false, 0,
                base, base));
        when(store.getAllEntries("user-1")).thenReturn(fourExisting(base), after);
        when(store.countEntries("user-1")).thenReturn(4L, 6L);
        when(store.upsert(any())).thenReturn("id-food");

        String result = tool.rememberFact("food", "pasta", "fact", "self");

        assertTrue(result.contains("✅ Remembered"), result);
        verify(store, never()).deleteEntryIfUnchanged(anyString(), any());
        verify(store, never()).deleteEntry(anyString());
    }

    @Test
    void rememberFact_concurrentInsertOvershootsTheCap_evictModeEvictsTheOldestOwnEntry() throws Exception {
        config.setMaxEntriesPerUser(5);
        config.setOnCapReached("evict_oldest");
        tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        Instant base = Instant.now();
        var after = new ArrayList<>(fourExisting(base));
        after.add(storedAt("drink", "agent-2", base.minusSeconds(1)));
        after.add(storedAt("food", "agent-1", base));
        when(store.getAllEntries("user-1")).thenReturn(fourExisting(base), after);
        when(store.countEntries("user-1")).thenReturn(4L, 6L);
        when(store.upsert(any())).thenReturn("id-food");

        String result = tool.rememberFact("food", "pasta", "fact", "self");

        assertTrue(result.contains("✅ Remembered"), result);
        verify(store).deleteEntry("id-a");
        verify(store, never()).deleteEntry("id-food");
    }
}
