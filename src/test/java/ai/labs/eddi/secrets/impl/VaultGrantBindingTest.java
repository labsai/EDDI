/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.ISecretProvider.GrantIntegrityException;
import ai.labs.eddi.secrets.crypto.VaultGrantBinding.Field;
import ai.labs.eddi.secrets.crypto.VaultSaltManager;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.persistence.PersistenceException;
import ai.labs.eddi.utils.LogCaptureSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A secret's grant lists ({@code allowedAgents}, {@code allowedHosts}) are
 * believed only with their keyed tag. Each nested class is one row of the
 * matrix that decides whether that can be rolled out: no path may make a secret
 * unreadable for good, and after the upgrade window no list without a valid tag
 * may be believed.
 * <p>
 * Real AES-GCM and HMAC over the in-memory store: every claim here is "this
 * resolves" or "this is refused".
 */
class VaultGrantBindingTest {

    private static final String MASTER = "master-key-one-1234567890";
    private static final String TENANT = "acme";
    private static final SecretReference KEY = new SecretReference(TENANT, "api-key");
    private static final Instant START = Instant.parse("2026-12-25T08:00:00Z");
    private static final Duration SETTLE = Duration.ofHours(24);

    private InMemorySecretPersistence persistence;
    private Instant now;
    private VaultSecretProvider vault;

    @BeforeEach
    void setUp() throws Exception {
        persistence = new InMemorySecretPersistence();
        now = START;
        vault = node();
        vault.store(KEY, "s3cret", "the key", List.of("agent-a"), List.of("api.example.com"));
    }

    /** A node of this version on the shared store. */
    private VaultSecretProvider node() {
        return node(MASTER);
    }

    private VaultSecretProvider node(String masterKey) {
        var provider = new VaultSecretProvider(Optional.of(masterKey), persistence, new VaultSaltManager(persistence), new SimpleMeterRegistry(),
                null);
        provider.initMetrics();
        provider.clock = () -> now;
        provider.bindingSettlePeriod = SETTLE;
        provider.onStartup(mock(StartupEvent.class));
        return provider;
    }

    /**
     * Refusals have started, with nothing having looked at the rows in between:
     * twice the period has passed. (The usual way there, the last pass at the end
     * of the period, tags what it finds; see {@link TheLastPass}.)
     */
    private void afterTheWindow() {
        now = START.plus(SETTLE).plus(SETTLE).plusSeconds(1);
    }

    /** The period is over; the last pass has not run. */
    private void afterThePeriod() {
        now = START.plus(SETTLE).plusSeconds(1);
    }

    private static List<String> uncheckedWarnings(Runnable body) {
        return LogCaptureSupport.captureRecordsOf(VaultGrantGuard.class, body).stream().filter(LogCaptureSupport.CapturedRecord::isWarning)
                .map(LogCaptureSupport.CapturedRecord::message).filter(message -> message.contains("without checking")).toList();
    }

    private static List<String> windowWarnings(Runnable body) {
        return LogCaptureSupport.captureRecordsOf(VaultGrantGuard.class, body).stream().filter(LogCaptureSupport.CapturedRecord::isWarning)
                .map(LogCaptureSupport.CapturedRecord::message).filter(message -> message.contains("Grant lists are now tagged")).toList();
    }

    private EncryptedSecret row() {
        return persistence.stored(TENANT, KEY.keyName());
    }

    private void assertRefused(VaultSecretProvider provider) {
        GrantIntegrityException refused = assertThrows(GrantIntegrityException.class, () -> provider.resolve(KEY));
        assertTrue(refused.getMessage().contains("/grant/accept"), "the refusal names the call that settles it: " + refused.getMessage());
        assertThrows(GrantIntegrityException.class, () -> provider.getMetadata(KEY), "a decision by the grant is refused as well");
    }

    @Nested
    @DisplayName("a row written by this version")
    class NewRow {

        @Test
        @DisplayName("carries a tag for each list and resolves, inside and after the window")
        void isTaggedAndResolves() throws Exception {
            assertNotNull(row().getAllowedAgentsTag());
            assertNotNull(row().getAllowedHostsTag());
            assertNotEquals(row().getAllowedAgentsTag(), row().getAllowedHostsTag());

            assertEquals("s3cret", vault.resolve(KEY));
            afterTheWindow();
            assertEquals("s3cret", vault.resolve(KEY));
            assertEquals(Set.of(), vault.unverifiedGrantKeys(TENANT));
        }

        @Test
        @DisplayName("every legitimate write of a list keeps it verifiable: grant edit, guarded grant edit, host edit, value rotation")
        void everyWriteKeepsTheTag() throws Exception {
            afterTheWindow();

            vault.updateGrant(KEY, List.of("agent-a", "agent-b"), null);
            assertEquals("s3cret", vault.resolve(KEY));

            vault.updateGrant(KEY, List.of("agent-b"), "narrowed", List.of("agent-b", "agent-a"));
            assertEquals("s3cret", vault.resolve(KEY));

            vault.updateAllowedHosts(KEY, List.of("api.example.com", "eu.example.com"));
            assertEquals("s3cret", vault.resolve(KEY));

            vault.updateAllowedHosts(KEY, List.of());
            assertEquals("s3cret", vault.resolve(KEY));

            // A rotation that restates nothing keeps both lists and both tags.
            vault.store(KEY, "rotated", null, null, null);
            assertEquals("rotated", vault.resolve(KEY));
            assertEquals(List.of("agent-b"), vault.getMetadata(KEY).allowedAgents());

            // A rotation that restates both replaces both, tags included.
            vault.store(KEY, "rotated-again", null, List.of("*"), List.of("api.example.com"));
            assertEquals("rotated-again", vault.resolve(KEY));
        }

        @Test
        @DisplayName("the same lists on another key have other tags: a tag cannot be carried to another row")
        void tagsAreBoundToTheRow() throws Exception {
            SecretReference other = new SecretReference(TENANT, "other-key");
            vault.store(other, "other", null, List.of("agent-a"), List.of("api.example.com"));
            EncryptedSecret otherRow = persistence.stored(TENANT, "other-key");
            assertNotEquals(row().getAllowedAgentsTag(), otherRow.getAllowedAgentsTag());

            // A narrow key takes over the open list of another row, tag and all.
            vault.store(new SecretReference(TENANT, "open-key"), "open", null, List.of("*"), List.of());
            EncryptedSecret open = persistence.stored(TENANT, "open-key");
            row().setAllowedHosts(open.getAllowedHosts());
            row().setAllowedHostsTag(open.getAllowedHostsTag());
            afterTheWindow();

            assertRefused(vault);
        }

        @Test
        @DisplayName("key rotations leave the tags valid: a DEK rotation and a KEK rotation touch neither list nor tag")
        void rotationsKeepTheTags() throws Exception {
            String agentsTag = row().getAllowedAgentsTag();
            String hostsTag = row().getAllowedHostsTag();

            vault.rotateDek(TENANT);
            String newMaster = "master-key-two-0987654321";
            vault.rotateKek(MASTER, newMaster);
            VaultSecretProvider restarted = node(newMaster);
            afterTheWindow();

            assertEquals(agentsTag, row().getAllowedAgentsTag());
            assertEquals(hostsTag, row().getAllowedHostsTag());
            assertEquals("s3cret", restarted.resolve(KEY));
        }
    }

    @Nested
    @DisplayName("a row from before the tags")
    class OldRow {

        @BeforeEach
        void writtenBeforeTheTags() {
            persistence.stripTags(TENANT, KEY.keyName());
        }

        @Test
        @DisplayName("inside the window it resolves and is tagged, so it also resolves after the window")
        void isTaggedOnRead() throws Exception {
            assertEquals("s3cret", vault.resolve(KEY));

            assertNotNull(row().getAllowedAgentsTag());
            assertNotNull(row().getAllowedHostsTag());
            afterTheWindow();
            assertEquals("s3cret", vault.resolve(KEY));
        }

        @Test
        @DisplayName("the pass at startup tags it without anybody reading it")
        void isTaggedByTheStartupPass() throws Exception {
            var result = vault.migrateBindings();

            assertEquals(1, result.grantsTagged());
            assertEquals(List.of(), result.grantsRefused());
            assertEquals(START.plus(SETTLE), result.grantWindowEnds());
            afterTheWindow();
            assertEquals("s3cret", vault.resolve(KEY));
            assertEquals(0, vault.migrateBindings().grantsTagged(), "the pass is idempotent");
        }

        @Test
        @DisplayName("after the window, never read and never swept, it is refused, listed, and one call makes it usable again")
        void afterTheWindowItNeedsConfirmation() throws Exception {
            afterTheWindow();

            assertRefused(vault);
            assertEquals(Set.of(KEY.keyName()), vault.unverifiedGrantKeys(TENANT));
            assertEquals(List.of(KEY), vault.migrateBindings().grantsRefused());
            // The administrator can still look at it.
            assertEquals(List.of("agent-a"), vault.getStoredMetadata(KEY).allowedAgents());

            var accepted = vault.acceptStoredGrants(TENANT, KEY.keyName()).confirmed();

            assertEquals(1, accepted.size());
            assertEquals(List.of("api.example.com"), accepted.getFirst().allowedHosts());
            assertEquals("s3cret", vault.resolve(KEY));
            assertEquals(Set.of(), vault.unverifiedGrantKeys(TENANT));
            assertEquals(List.of(), vault.acceptStoredGrants(null, null).confirmed(), "nothing is left to confirm");
        }

        @Test
        @DisplayName("confirming what was shown confirms only that: a list that is no longer the one shown is refused, and nothing is tagged")
        void confirmOnlyWhatWasShown() throws Exception {
            afterTheWindow();
            var shown = new ISecretProvider.ShownGrant(List.of("agent-a"), List.of("api.example.com"));
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);

            assertEquals(ISecretProvider.GrantAcceptance.CHANGED, vault.acceptStoredGrant(KEY, shown).outcome());
            assertNull(row().getAllowedHostsTag());
            assertRefused(vault);

            // Shown as it is stored now, in another spelling of the same lists.
            var current = new ISecretProvider.ShownGrant(List.of("agent-a", "agent-a"), List.of());
            assertEquals(ISecretProvider.GrantAcceptance.ACCEPTED, vault.acceptStoredGrant(KEY, current).outcome());
            assertEquals("s3cret", vault.resolve(KEY));
            assertEquals(ISecretProvider.GrantAcceptance.NOTHING_TO_CONFIRM, vault.acceptStoredGrant(KEY, current).outcome());
            assertThrows(ISecretProvider.SecretNotFoundException.class, () -> vault.acceptStoredGrant(new SecretReference(TENANT, "no-such"), null));
        }

        @Test
        @DisplayName("a list that changes between the comparison and the write is not confirmed unseen")
        void confirmLosesToAConcurrentChange() throws Exception {
            afterTheWindow();
            var shown = new ISecretProvider.ShownGrant(List.of("agent-a"), List.of("api.example.com"));
            persistence.beforeNextConfirm = () -> persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("*"));

            assertEquals(ISecretProvider.GrantAcceptance.CHANGED, vault.acceptStoredGrant(KEY, shown).outcome());
            assertRefused(vault);
        }

        @Test
        @DisplayName("confirming is one decision on both lists: if the other list changes meanwhile, neither tag is written")
        void confirmCoversBothLists() throws Exception {
            afterTheWindow();
            // Only the agent list awaits confirmation; the host list is tagged.
            vault.updateAllowedHosts(KEY, List.of("api.example.com"));
            var shown = new ISecretProvider.ShownGrant(List.of("agent-a"), List.of("api.example.com"));
            // A regular edit of the host list, with its own valid tag, lands after the
            // comparison.
            persistence.beforeNextConfirm = () -> {
                try {
                    node().updateAllowedHosts(KEY, List.of("elsewhere.example.net"));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };

            assertEquals(ISecretProvider.GrantAcceptance.CHANGED, vault.acceptStoredGrant(KEY, shown).outcome(),
                    "the pair that was shown is not stored any more");
            assertNull(row().getAllowedAgentsTag(), "the agent list was not confirmed on its own");
            assertRefused(vault);
        }

        @Test
        @DisplayName("a pass that runs past the end of the window does not tag what it reads after it")
        void passStopsTaggingWhenTheWindowCloses() throws Exception {
            vault.store(new SecretReference(TENANT, "second"), "v", null, List.of("*"), null);
            persistence.stripTags(TENANT, "second");
            // The window closes while the first row is being tagged.
            persistence.beforeNextBindTag = VaultGrantBindingTest.this::afterTheWindow;

            var result = vault.migrateBindings();

            assertEquals(1, result.grantsTagged());
            assertEquals(1, result.grantsRefused().size(), "the row read after the deadline is refused, not tagged");
        }

        @Test
        @DisplayName("a host edit that names the list it was loaded as does not put back a host removed meanwhile")
        void hostEditIsConditional() throws Exception {
            vault.resolve(KEY);
            vault.updateAllowedHosts(KEY, List.of("api.example.com", "old.example.com"));
            // Somebody narrows the list; an editor that loaded the wider one saves it back.
            node().updateAllowedHosts(KEY, List.of("api.example.com"));

            var conflict = assertThrows(ISecretProvider.HostsConflictException.class,
                    () -> vault.updateAllowedHosts(KEY, List.of("api.example.com", "old.example.com"),
                            List.of("old.example.com", "api.example.com")));

            assertEquals(List.of("api.example.com"), conflict.getCurrentAllowedHosts());
            assertEquals(List.of("api.example.com"), vault.getStoredMetadata(KEY).allowedHosts());
            // With the list as it is now, the write goes through and is tagged.
            vault.updateAllowedHosts(KEY, List.of("api.example.com", "eu.example.com"), List.of("api.example.com"));
            afterTheWindow();
            assertEquals(List.of("api.example.com", "eu.example.com"), vault.getMetadata(KEY).allowedHosts());
        }

        @Test
        @DisplayName("after the window, replacing both lists through the normal edits repairs it too")
        void editingRepairs() throws Exception {
            afterTheWindow();

            vault.updateGrant(KEY, List.of("agent-a"), null);
            assertRefused(vault); // the host list is still not believed
            vault.updateAllowedHosts(KEY, List.of("api.example.com"));

            assertEquals("s3cret", vault.resolve(KEY));
        }

        @Test
        @DisplayName("a grant edit that lands while the row is being tagged wins, and its own tag verifies")
        void concurrentEditWins() throws Exception {
            persistence.beforeNextBindTag = () -> {
                try {
                    node().updateGrant(KEY, List.of("agent-z"), null);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };

            vault.resolve(KEY);
            afterTheWindow();

            assertEquals(List.of("agent-z"), vault.getMetadata(KEY).allowedAgents());
            assertEquals("s3cret", vault.resolve(KEY));
        }

        @Test
        @DisplayName("a row whose tagging lost its race is not reported as tagged or accepted, and stays refused")
        void lostRaceIsNotReported() throws Exception {
            // Inside the window: something that writes no tags changes the list between
            // the pass's read and its guarded write.
            persistence.beforeNextBindTag = () -> persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("agent-x"));
            assertEquals(0, vault.migrateBindings().grantsTagged(), "the agent list was not the one the tag was made for");

            afterTheWindow();
            persistence.stored(TENANT, KEY.keyName()).setAllowedHostsTag(null);
            persistence.beforeNextConfirm = () -> persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("agent-y"));

            var result = vault.acceptStoredGrants(null, null);
            assertEquals(List.of(), result.confirmed(), "the administrator did not see agent-y");
            // And it is said: the call did not settle this secret.
            assertEquals(List.of(KEY.keyName()), result.unresolved().stream().map(metadata -> metadata.keyName()).toList());
            assertEquals(List.of("agent-y"), result.unresolved().getFirst().allowedAgents());
            assertThrows(GrantIntegrityException.class, () -> vault.resolve(KEY));
        }

        @Test
        @DisplayName("under enforce there is no window: it is refused at once")
        void enforceHasNoWindow() {
            vault.grantMode = VaultGrantGuard.Mode.ENFORCE;

            assertRefused(vault);
        }

        @Test
        @DisplayName("with the check off it resolves whenever")
        void offChecksNothing() throws Exception {
            vault.grantMode = VaultGrantGuard.Mode.OFF;
            afterTheWindow();

            assertEquals("s3cret", vault.resolve(KEY));
            assertEquals(Set.of(), vault.unverifiedGrantKeys(TENANT));
        }
    }

    @Nested
    @DisplayName("a list changed without its tag")
    class ChangedOutsideEddi {

        @Test
        @DisplayName("a cleared host list, which would mean 'any destination', is refused after the window")
        void clearedHostsAreRefused() {
            afterTheWindow();
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);

            assertRefused(vault);
        }

        @Test
        @DisplayName("a widened agent list is refused after the window, and so is one with an entry added")
        void widenedAgentsAreRefused() {
            afterTheWindow();
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("*"));
            assertRefused(vault);

            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("agent-a", "agent-x"));
            assertRefused(vault);
        }

        @Test
        @DisplayName("a removed tag is refused after the window: 'no tag' is not 'an old row' any more")
        void strippedTagIsRefused() {
            afterTheWindow();
            row().setAllowedHostsTag(null);
            row().setAllowedHosts(List.of());

            assertRefused(vault);
        }

        @Test
        @DisplayName("the same list in another spelling still verifies: order, duplicates, and the spellings of 'everyone'")
        void spellingDoesNotMatter() throws Exception {
            vault.updateGrant(KEY, List.of("agent-a", "agent-b"), null);
            afterTheWindow();

            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("agent-b", "agent-a", "agent-b"));
            assertEquals("s3cret", vault.resolve(KEY));

            vault.updateGrant(KEY, List.of("*"), null);
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, null);
            assertEquals("s3cret", vault.resolve(KEY));
            vault.updateAllowedHosts(KEY, List.of());
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);
            assertEquals("s3cret", vault.resolve(KEY));
        }
    }

    @Nested
    @DisplayName("the end of the period")
    class TheLastPass {

        @Test
        @DisplayName("a grant an old node edited late, on a secret nobody read, is tagged by the last pass instead of being refused")
        void coldEditIsTaggedByTheLastPass() throws Exception {
            vault.migrateBindings();
            now = START.plus(SETTLE).minusSeconds(60);
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, List.of("api.example.com", "eu.example.com"));
            afterThePeriod();

            var last = vault.migrateBindings();

            assertEquals(1, last.grantsTagged());
            assertEquals(List.of(), last.grantsRefused());
            assertNull(last.nextPassDue(), "nothing is owed any more");
            assertEquals("s3cret", vault.resolve(KEY));
            assertEquals(List.of("api.example.com", "eu.example.com"), vault.getMetadata(KEY).allowedHosts());
        }

        @Test
        @DisplayName("nothing is refused between the end of the period and the last pass, and such a read asks for the pass")
        void nothingIsRefusedBeforeTheLastPass() throws Exception {
            int[] asked = new int[1];
            vault.onLastPassOwed(() -> asked[0]++);
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("agent-a", "agent-b"));
            afterThePeriod();

            assertFalse(vault.isGrantUnverified(KEY), "the listing agrees with the read");
            assertEquals("s3cret", vault.resolve(KEY));

            assertTrue(asked[0] > 0);
            assertNull(vault.migrateBindings().grantWindowEnds(), "that pass was the last one");
        }

        @Test
        @DisplayName("once the last pass is recorded every node refuses a list without a valid tag, at once")
        void afterTheLastPassEveryNodeRefuses() throws Exception {
            VaultSecretProvider second = node();
            second.resolve(KEY);
            afterThePeriod();
            // The second node has decided "still accepted" once already.
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("agent-a", "agent-b"));
            assertEquals("s3cret", second.resolve(KEY));

            vault.migrateBindings();
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);

            assertRefused(second);
            assertRefused(vault);
            assertTrue(second.isGrantUnverified(KEY));
        }

        @Test
        @DisplayName("a start after the deadline runs the last pass, when the record is not there yet")
        void aLateStartRunsTheLastPass() throws Exception {
            persistence.stripTags(TENANT, KEY.keyName());
            now = START.plus(SETTLE).plus(Duration.ofHours(5));

            var result = node().migrateBindings();

            assertEquals(1, result.grantsTagged());
            assertNotNull(persistence.meta.get(VaultGrantGuard.FINAL_META_KEY));
            assertNull(result.grantWindowEnds(), "nothing is owed for the grant lists any more");
        }

        @Test
        @DisplayName("a pass that began before the period ended, or left a row untagged, is not the last pass and is owed again")
        void anUnfinishedPassRecordsNothing() throws Exception {
            now = START.plus(SETTLE).minusSeconds(1);
            assertEquals(START.plus(SETTLE), vault.migrateBindings().nextPassDue());
            assertNull(persistence.meta.get(VaultGrantGuard.FINAL_META_KEY));

            afterThePeriod();
            persistence.stripTags(TENANT, KEY.keyName());
            // Something that writes no tags changes the list under the pass.
            persistence.beforeNextBindTag = () -> persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("agent-x"));

            var unfinished = vault.migrateBindings();

            assertEquals(0, unfinished.grantsTagged());
            assertEquals(START.plus(SETTLE), unfinished.nextPassDue(), "due and not done: it is repeated");
            assertNull(persistence.meta.get(VaultGrantGuard.FINAL_META_KEY));

            assertNull(vault.migrateBindings().grantWindowEnds());
            assertNotNull(persistence.meta.get(VaultGrantGuard.FINAL_META_KEY));
        }

        @Test
        @DisplayName("the pass is claimed by one node for ten minutes: another stands back, the holder may repeat, and a stale claim is taken over")
        void oneNodeAtATimeTakesTheLastPass() {
            VaultSecretProvider second = node();
            afterThePeriod();

            assertTrue(vault.claimLastPass());
            assertFalse(second.claimLastPass(), "another node holds it");
            now = now.plus(Duration.ofMinutes(5));
            assertTrue(vault.claimLastPass(), "the holder's own repeat is not turned away");
            assertFalse(second.claimLastPass());
            assertEquals(VaultSecretProvider.LastPass.OWED, second.lastPass(),
                    "and it can tell without walking the rows that the pass is still owed");

            now = now.plus(Duration.ofMinutes(11));
            assertTrue(second.claimLastPass(), "a claim nobody renewed is taken over");
            assertFalse(vault.claimLastPass());
        }

        @Test
        @DisplayName("while the records cannot be read a read is refused, but whoever runs the pass is told 'unknown', never 'nothing owed'")
        void anUnreadableRecordIsUnknownToTheWorkerAndClosedToARead() throws Exception {
            VaultSecretProvider second = node();
            second.resolve(KEY);
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, List.of("api.example.com", "eu.example.com"));
            afterThePeriod();
            assertEquals(VaultSecretProvider.LastPass.OWED, second.grantListsLastPass());

            persistence.metaReadFailure = new PersistenceException("store unreachable");

            assertEquals(VaultSecretProvider.LastPass.UNKNOWN, second.grantListsLastPass());
            assertEquals(VaultSecretProvider.LastPass.UNKNOWN, second.lastPass());
            assertThrows(ISecretProvider.SecretProviderException.class, () -> second.resolve(KEY), "the read decision stays closed");

            persistence.metaReadFailure = null;
            assertEquals(VaultSecretProvider.LastPass.OWED, second.grantListsLastPass(), "and the pass is still owed when the store is back");
            var last = second.migrateBindings();
            assertEquals(1, last.grantsTagged());
            assertEquals(VaultSecretProvider.LastPass.NOT_OWED, last.grantLists());
            assertEquals("s3cret", second.resolve(KEY));
        }

        @Test
        @DisplayName("a row the last pass refused only because the record could not be read leaves the pass unfinished, and the repeat tags it")
        void aRowRefusedOnAnUnreadableRecordLeavesThePassUnfinished() throws Exception {
            SecretReference second = new SecretReference(TENANT, "second");
            vault.store(second, "v", null, List.of("*"), null);
            persistence.stripTags(TENANT, KEY.keyName());
            persistence.stripTags(TENANT, second.keyName());
            afterThePeriod();
            // The record of the last pass cannot be read for a moment, while the pass
            // is between its first and its second row; then the store is back.
            persistence.beforeNextBindTag = () -> persistence.failNextMetaReadOf = VaultGrantGuard.FINAL_META_KEY;

            var unfinished = vault.migrateBindings();

            assertEquals(1, unfinished.grantsTagged());
            assertEquals(1, unfinished.grantsRefused().size(), "the read decision for that row stayed closed");
            assertNull(persistence.meta.get(VaultGrantGuard.FINAL_META_KEY), "but the pass did not end the window over it");
            assertEquals(VaultSecretProvider.LastPass.OWED, unfinished.grantLists());

            var repeat = vault.migrateBindings();

            assertEquals(1, repeat.grantsTagged());
            assertEquals(List.of(), repeat.grantsRefused());
            assertNotNull(persistence.meta.get(VaultGrantGuard.FINAL_META_KEY));
        }

        @Test
        @DisplayName("a row the pass refuses because the last pass is really recorded stays refused, and nothing is owed")
        void aRowRefusedOnARecordedLastPassStaysRefused() throws Exception {
            afterThePeriod();
            vault.migrateBindings();
            persistence.stripTags(TENANT, KEY.keyName());

            var later = node().migrateBindings();

            assertEquals(1, later.grantsRefused().size());
            assertEquals(VaultSecretProvider.LastPass.NOT_OWED, later.grantLists());
        }

        @Test
        @DisplayName("what is not owed is said from the records or the clock: enforce, a recorded last pass, twice the period")
        void notOwedIsStoredOrComputed() throws Exception {
            assertEquals(VaultSecretProvider.LastPass.OWED, vault.grantListsLastPass(), "the period is running");
            afterThePeriod();
            vault.migrateBindings();
            assertEquals(VaultSecretProvider.LastPass.NOT_OWED, node().grantListsLastPass(), "recorded");

            persistence.meta.remove(VaultGrantGuard.FINAL_META_KEY);
            afterTheWindow();
            assertEquals(VaultSecretProvider.LastPass.NOT_OWED, node().grantListsLastPass(), "twice the period has passed");

            VaultSecretProvider enforcing = node();
            enforcing.grantMode = VaultGrantGuard.Mode.ENFORCE;
            now = START;
            assertEquals(VaultSecretProvider.LastPass.NOT_OWED, enforcing.grantListsLastPass());
        }

        @Test
        @DisplayName("under enforce nothing waits for a last pass")
        void enforceDoesNotWait() {
            persistence.stripTags(TENANT, KEY.keyName());
            afterThePeriod();
            vault.grantMode = VaultGrantGuard.Mode.ENFORCE;

            assertRefused(vault);
        }

        @Test
        @DisplayName("taking the record of the last pass away, or damaging it, never brings acceptance back after twice the period")
        void theRecordOfTheLastPassCannotBeUsedToReopen() throws Exception {
            afterThePeriod();
            vault.migrateBindings();
            String recorded = persistence.meta.get(VaultGrantGuard.FINAL_META_KEY);
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);
            assertRefused(node());

            // Damaged: counts as recorded.
            persistence.meta.put(VaultGrantGuard.FINAL_META_KEY, "v1|0|forged");
            assertRefused(node());

            // Removed after twice the period: the pass is not owed any more.
            persistence.meta.remove(VaultGrantGuard.FINAL_META_KEY);
            afterTheWindow();
            VaultSecretProvider later = node();
            assertRefused(later);
            assertEquals(1, later.migrateBindings().grantsRefused().size(), "and the pass lists it instead of tagging it");
            assertNull(persistence.meta.get(VaultGrantGuard.FINAL_META_KEY));
            assertNotNull(recorded);
        }

        @Test
        @DisplayName("without the last pass, twice the period is where acceptance ends")
        void theLastPassIsOwedForOneMorePeriodOnly() throws Exception {
            persistence.stripTags(TENANT, KEY.keyName());
            now = START.plus(SETTLE).plus(SETTLE).minusSeconds(1);
            assertFalse(vault.isGrantUnverified(KEY));

            afterTheWindow();

            assertRefused(vault);
        }
    }

    @Nested
    @DisplayName("confirming every stored grant at once")
    class BulkConfirmation {

        private final SecretReference other = new SecretReference(TENANT, "second");

        @BeforeEach
        void twoSecretsNeedConfirming() throws Exception {
            vault.store(other, "v", null, List.of("agent-b"), List.of("b.example.com"));
            persistence.stripTags(TENANT, KEY.keyName());
            persistence.stripTags(TENANT, other.keyName());
            afterTheWindow();
        }

        @Test
        @DisplayName("the answer names each grant as it was confirmed, also when a list is changed right after its confirmation")
        void theAnswerIsWhatWasConfirmed() throws Exception {
            // Something that writes no tags changes the first confirmed secret's
            // hosts while the call is still going through the others.
            String[] changed = new String[1];
            persistence.afterNextConfirm = () -> {
                changed[0] = persistence.secrets.values().stream().filter(row -> row.getAllowedAgentsTag() != null).findFirst().orElseThrow()
                        .getKeyName();
                persistence.writeListWithoutTag(TENANT, changed[0], Field.HOSTS, List.of("elsewhere.example.net"));
            };

            var result = vault.acceptStoredGrants(null, null);

            assertEquals(2, result.confirmed().size());
            assertFalse(result.interrupted());
            var first = result.confirmed().stream().filter(metadata -> metadata.keyName().equals(changed[0])).findFirst().orElseThrow();
            assertFalse(first.allowedHosts().contains("elsewhere.example.net"), "the answer is the record of what was confirmed");
            assertTrue(vault.isGrantUnverified(new SecretReference(TENANT, changed[0])), "and the later change is not covered by it");
        }

        @Test
        @DisplayName("a call that fails part-way still says what it had confirmed; the repeat confirms the rest and lists only that")
        void anInterruptedCallNamesWhatItConfirmed() throws Exception {
            persistence.afterNextConfirm = () -> persistence.beforeNextConfirm = () -> {
                throw new PersistenceException("store unreachable");
            };

            var interrupted = vault.acceptStoredGrants(null, null);

            assertTrue(interrupted.interrupted());
            assertEquals(1, interrupted.confirmed().size());
            String done = interrupted.confirmed().getFirst().keyName();
            assertFalse(vault.isGrantUnverified(new SecretReference(TENANT, done)));

            var repeat = vault.acceptStoredGrants(null, null);

            assertFalse(repeat.interrupted());
            assertEquals(1, repeat.confirmed().size());
            assertNotEquals(done, repeat.confirmed().getFirst().keyName());
            assertEquals(Set.of(), vault.unverifiedGrantKeys(TENANT));
        }

        @Test
        @DisplayName("a call that fails before it confirmed anything fails as a whole")
        void aCallThatConfirmedNothingFails() {
            persistence.beforeNextConfirm = () -> {
                throw new PersistenceException("store unreachable");
            };

            assertThrows(ISecretProvider.SecretProviderException.class, () -> vault.acceptStoredGrants(null, null));
        }
    }

    @Nested
    @DisplayName("a cluster with nodes of the previous version")
    class MixedCluster {

        @Test
        @DisplayName("inside the window an old node's grant edit is accepted and tagged, and holds after the window")
        void oldNodeEditIsAccepted() throws Exception {
            // The old node writes the list and knows nothing of the tag.
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("agent-a", "agent-b"));

            assertEquals("s3cret", vault.resolve(KEY));
            afterTheWindow();
            assertEquals(List.of("agent-a", "agent-b"), vault.getMetadata(KEY).allowedAgents());
        }

        @Test
        @DisplayName("a secret an old node creates inside the window is tagged by the next read")
        void oldNodeCreateIsAccepted() throws Exception {
            vault.store(new SecretReference(TENANT, "from-old-node"), "v", null, List.of("*"), null);
            persistence.stripTags(TENANT, "from-old-node");

            assertEquals("v", vault.resolve(new SecretReference(TENANT, "from-old-node")));
            afterTheWindow();
            assertEquals("v", vault.resolve(new SecretReference(TENANT, "from-old-node")));
        }

        @Test
        @DisplayName("a second node of this version shares the first node's window instead of opening its own")
        void theWindowIsTheDeploymentsNotTheNodes() throws Exception {
            now = START.plus(Duration.ofHours(23));
            VaultSecretProvider second = node();
            persistence.stripTags(TENANT, KEY.keyName());
            now = START.plus(Duration.ofHours(49));

            assertRefused(second);
        }

        @Test
        @DisplayName("an old node still editing after the window makes the secret need confirmation; the edit is not lost")
        void oldNodeAfterTheWindow() throws Exception {
            afterTheWindow();
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, List.of("agent-b"));

            assertRefused(vault);
            vault.acceptStoredGrants(TENANT, KEY.keyName());

            assertEquals(List.of("agent-b"), vault.getMetadata(KEY).allowedAgents());
        }
    }

    @Nested
    @DisplayName("the record of when tagging began")
    class Record {

        @Test
        @DisplayName("removing it does not open a new window while tagged rows exist")
        void removedRecordDoesNotReopen() {
            afterTheWindow();
            persistence.meta.remove(VaultGrantGuard.META_KEY);
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);

            assertRefused(node());
        }

        @Test
        @DisplayName("a record written without the key is not believed, and does not open a window either")
        void forgedRecordIsNotBelieved() {
            afterTheWindow();
            persistence.meta.put(VaultGrantGuard.META_KEY, "v1|" + now.toEpochMilli() + "|forged");
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);

            assertRefused(node());
        }

        @Test
        @DisplayName("removing the record and the tag key together does not open a new window either: the rows still carry tags")
        void removedRecordAndKeyDoNotReopen() throws Exception {
            afterTheWindow();
            persistence.meta.remove(VaultGrantGuard.META_KEY);
            persistence.meta.remove("vault-checksum-key");
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);

            VaultSecretProvider restarted = node();

            assertThrows(GrantIntegrityException.class, () -> restarted.resolve(KEY));
            assertThrows(GrantIntegrityException.class, () -> restarted.getMetadata(KEY));
            assertEquals(Set.of(KEY.keyName()), restarted.unverifiedGrantKeys(TENANT));
        }

        @Test
        @DisplayName("removing the record and damaging the tag key refuses a tagged row, and says how to get back")
        void removedRecordAndDamagedKeyRefuse() throws Exception {
            afterTheWindow();
            persistence.meta.remove(VaultGrantGuard.META_KEY);
            persistence.meta.put("vault-checksum-key", "not-a-wrapped-key");
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);

            VaultSecretProvider restarted = node();

            GrantIntegrityException refused = assertThrows(GrantIntegrityException.class, () -> restarted.resolve(KEY));
            assertTrue(refused.getMessage().contains("adopt-master-key"), refused.getMessage());
            // The administrator's views keep working, and mark the secret.
            assertEquals(List.of("agent-a"), restarted.getStoredMetadata(KEY).allowedAgents());
            assertEquals(Set.of(KEY.keyName()), restarted.unverifiedGrantKeys(TENANT));
            assertTrue(restarted.isGrantUnverified(KEY));
            GrantIntegrityException notAccepted = assertThrows(GrantIntegrityException.class,
                    () -> restarted.acceptStoredGrants(TENANT, KEY.keyName()));
            assertTrue(notAccepted.getMessage().contains("adopt-master-key"), notAccepted.getMessage());
        }

        @Test
        @DisplayName("a node that has read the record opens no window when it is gone, with or without tags; the stored grants are confirmed")
        void aRunningNodeOpensNoWindow() throws Exception {
            afterTheWindow();
            // The whole store as it was before the upgrade: no record, no tags.
            persistence.meta.remove(VaultGrantGuard.META_KEY);
            persistence.stripTags(TENANT, KEY.keyName());

            assertRefused(vault);
            assertRefused(node());
            assertNull(row().getAllowedHostsTag());

            assertEquals(1, vault.acceptStoredGrants(null, null).confirmed().size());
            assertEquals("s3cret", vault.resolve(KEY));
            assertEquals("s3cret", node().resolve(KEY));
        }

        @Test
        @DisplayName("a record that is there and cannot be read opens no window although no row carries a tag, on a running node and on a new one")
        void anUnreadableRecordOpensNoWindow() {
            for (boolean text : new boolean[]{true, false}) {
                for (boolean running : new boolean[]{true, false}) {
                    assertDoesNotThrow(VaultGrantBindingTest.this::setUp);
                    afterTheWindow();
                    persistence.stripTags(TENANT, KEY.keyName());
                    if (text) {
                        persistence.meta.put(VaultGrantGuard.META_KEY, "v1|" + now.toEpochMilli() + "|other");
                    } else {
                        persistence.damageMeta(VaultGrantGuard.META_KEY);
                    }

                    assertRefused(running ? vault : node());
                }
            }
        }

        @Test
        @DisplayName("the first start on stored secrets opens the window and says so once; later nodes take over that record, and a new vault warns of nothing")
        void anUpgradeOpensOneWindow() throws Exception {
            persistence.meta.remove(VaultGrantGuard.META_KEY);
            persistence.stripTags(TENANT, KEY.keyName());
            now = START.plus(Duration.ofDays(30));

            List<String> warnings = windowWarnings(() -> assertDoesNotThrow(() -> node().resolve(KEY)));
            assertEquals(1, warnings.size(), String.valueOf(warnings));
            assertTrue(warnings.getFirst().startsWith("[SECURITY]") && warnings.getFirst().contains("holds 1 secret(s)"), warnings.getFirst());
            String record = persistence.meta.get(VaultGrantGuard.META_KEY);

            persistence.stripTags(TENANT, KEY.keyName());
            now = now.plusSeconds(3600);
            assertEquals(List.of(), windowWarnings(() -> assertDoesNotThrow(() -> node().resolve(KEY))));
            assertEquals(record, persistence.meta.get(VaultGrantGuard.META_KEY));

            persistence = new InMemorySecretPersistence();
            assertEquals(List.of(), windowWarnings(() -> assertDoesNotThrow(() -> node().store(KEY, "v", null, List.of("*"), null))));
        }

        @Test
        @DisplayName("with the record and every tag removed the store looks not yet upgraded; only enforce refuses that")
        void everythingRemovedLooksLikeAFirstUpgrade() throws Exception {
            afterTheWindow();
            persistence.meta.remove(VaultGrantGuard.META_KEY);
            persistence.stripTags(TENANT, KEY.keyName());
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);

            VaultSecretProvider enforcing = node();
            enforcing.grantMode = VaultGrantGuard.Mode.ENFORCE;
            assertRefused(enforcing);

            // The documented limit of a record kept in the same database.
            assertEquals("s3cret", node().resolve(KEY));
        }
    }

    @Nested
    @DisplayName("a restored copy")
    class RestoredCopy {

        @Test
        @DisplayName("secrets from before the tags put into an upgraded store are refused, and one call accepts them all")
        void olderSecretsIntoNewerStore() throws Exception {
            vault.store(new SecretReference("other-tenant", "k"), "v2", null, List.of("*"), null);
            afterTheWindow();
            persistence.stripTags(TENANT, KEY.keyName());
            persistence.stripTags("other-tenant", "k");

            assertRefused(vault);

            var all = vault.acceptStoredGrants(null, null);
            assertEquals(2, all.confirmed().size());
            assertEquals(List.of(), all.unresolved());
            assertEquals("s3cret", vault.resolve(KEY));
            assertEquals("v2", vault.resolve(new SecretReference("other-tenant", "k")));
        }

        @Test
        @DisplayName("an older state of the same row, list and tag together, still verifies: a tag is not a version")
        void olderStateOfTheSameRow() throws Exception {
            List<String> oldHosts = row().getAllowedHosts();
            String oldTag = row().getAllowedHostsTag();
            vault.updateAllowedHosts(KEY, List.of("eu.example.com"));
            afterTheWindow();

            row().setAllowedHosts(oldHosts);
            row().setAllowedHostsTag(oldTag);

            assertEquals("s3cret", vault.resolve(KEY));
        }
    }

    @Nested
    @DisplayName("a store that cannot keep the record")
    class NoMetadata {

        /** A node that has started but not yet looked at the record. */
        private VaultSecretProvider nodeOnAStoreThatLostItsMetadata() {
            VaultSecretProvider fresh = node();
            persistence.meta.remove(VaultGrantGuard.META_KEY);
            persistence.noMetadata = true;
            return fresh;
        }

        @Test
        @DisplayName("under enforce a store that cannot keep the record hands nothing out unverified")
        void enforceRefusesWithoutMetadata() throws Exception {
            VaultSecretProvider fresh = nodeOnAStoreThatLostItsMetadata();
            fresh.grantMode = VaultGrantGuard.Mode.ENFORCE;

            GrantIntegrityException refused = assertThrows(GrantIntegrityException.class, () -> fresh.resolve(KEY));
            assertTrue(refused.getMessage().contains("keeps no vault metadata"), refused.getMessage());
        }

        @Test
        @DisplayName("without a record or a key, a row that carries tags is not passed as 'never tagged'")
        void taggedRowIsNotPassedAsUntagged() throws Exception {
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);
            VaultSecretProvider fresh = nodeOnAStoreThatLostItsMetadata();

            assertThrows(GrantIntegrityException.class, () -> fresh.resolve(KEY));
            assertTrue(fresh.isGrantUnverified(KEY));
        }

        @Test
        @DisplayName("an existing secret keeps resolving where the store by its type records nothing, and that is logged once")
        void resolvesWithoutACheck() throws Exception {
            persistence.stripTags(TENANT, KEY.keyName());
            persistence.noMetadata = true;
            afterTheWindow();

            List<String> said = uncheckedWarnings(() -> {
                assertDoesNotThrow(() -> vault.resolve(KEY));
                assertDoesNotThrow(() -> vault.resolve(KEY));
            });
            assertEquals(1, said.size());
            assertTrue(said.getFirst().contains("keeps no vault metadata"), said.getFirst());
            assertNull(row().getAllowedHostsTag());
        }
    }

    @Nested
    @DisplayName("why nothing can be checked")
    class Unusable {

        @Test
        @DisplayName("a stored key that does not open refuses a row without tags as well, names the way back, and the pass lists it")
        void anUnusableKeyRefusesUntaggedRows() throws Exception {
            persistence.stripTags(TENANT, KEY.keyName());
            persistence.meta.put("vault-checksum-key", "not-a-wrapped-key");
            VaultSecretProvider restarted = node();

            GrantIntegrityException refused = assertThrows(GrantIntegrityException.class, () -> restarted.resolve(KEY));

            assertTrue(refused.getMessage().contains("adopt-master-key"), refused.getMessage());
            assertTrue(restarted.isGrantUnverified(KEY));
            assertEquals(1, restarted.grantGuard.sweep().refused().size());

            // The way back.
            assertEquals(1, restarted.adoptCurrentMasterKey().grants().confirmed().size());
            assertEquals("s3cret", restarted.resolve(KEY));
        }

        @Test
        @DisplayName("while the store does not answer, a node that has loaded nothing yet refuses every row and says to try again; it ends by itself")
        void aStoreFailureRefusesUntilTheStoreAnswers() throws Exception {
            persistence.stripTags(TENANT, KEY.keyName());
            VaultSecretProvider fresh = node();
            persistence.metaReadFailure = new PersistenceException("store unreachable");

            GrantIntegrityException refused = assertThrows(GrantIntegrityException.class, () -> fresh.resolve(KEY));

            assertTrue(refused.getMessage().contains("database") && refused.getMessage().contains("try again"), refused.getMessage());
            assertFalse(refused.getMessage().contains("adopt-master-key"), refused.getMessage());
            assertTrue(fresh.isGrantUnverified(KEY));
            assertEquals(Set.of(KEY.keyName()), fresh.unverifiedGrantKeys(TENANT));

            persistence.metaReadFailure = null;
            assertEquals("s3cret", fresh.resolve(KEY));
            assertNotNull(row().getAllowedHostsTag(), "checked and tagged as soon as the store answers");
        }

        @Test
        @DisplayName("a short store failure on a running node changes nothing for a verified secret, and a changed one stays refused as before")
        void aRunningNodeKeepsWhatItLoaded() throws Exception {
            SecretReference changed = new SecretReference(TENANT, "changed");
            vault.store(changed, "v2", null, List.of("agent-b"), null);
            afterTheWindow();
            assertEquals("s3cret", vault.resolve(KEY));
            persistence.writeListWithoutTag(TENANT, "changed", Field.AGENTS, List.of("*"));
            persistence.metaReadFailure = new PersistenceException("store unreachable");

            assertEquals("s3cret", vault.resolve(KEY));
            var refused = assertThrows(GrantIntegrityException.class, () -> vault.resolve(changed));
            assertTrue(refused.getMessage().contains("/grant/accept"), refused.getMessage());
            // The failed look at the record did not cost the node what it knew.
            assertEquals("s3cret", vault.resolve(KEY));
            now = now.plusSeconds(120);
            assertThrows(GrantIntegrityException.class, () -> vault.resolve(changed));
            assertEquals("s3cret", vault.resolve(KEY));

            persistence.metaReadFailure = null;
            assertEquals("s3cret", vault.resolve(KEY));
        }

        @Test
        @DisplayName("with no key stored and a master key check that does not open, a row without tags is refused as well; the two named calls repair it")
        void aMasterKeyCheckThatDoesNotOpen() throws Exception {
            for (boolean damaged : new boolean[]{false, true}) {
                persistence.stripTags(TENANT, KEY.keyName());
                persistence.meta.remove("vault-checksum-key");
                if (damaged) {
                    persistence.damageMeta(VaultSecretProvider.KEK_CHECK_META_KEY);
                } else {
                    persistence.meta.put(VaultSecretProvider.KEK_CHECK_META_KEY, "Z2FyYmFnZQ==:Z2FyYmFnZWdhcmJhZ2U=");
                }
                VaultSecretProvider restarted = node();

                var refused = assertThrows(GrantIntegrityException.class, () -> restarted.resolve(KEY));
                assertTrue(refused.getMessage().contains("vault-kek-check"), refused.getMessage());
                assertTrue(refused.getMessage().contains("restart this node with the new one"), refused.getMessage());
                assertTrue(restarted.isGrantUnverified(KEY));

                restarted.adoptCurrentMasterKey();
                restarted.acceptStoredGrants(null, null);
                assertEquals("s3cret", restarted.resolve(KEY));
                assertEquals("s3cret", node().resolve(KEY), "and on a node started afterwards");
            }
        }

        @Test
        @DisplayName("a key entry that exists and holds no text is a damaged key, not a missing one: refused, and adopting the master key replaces it")
        void aKeyEntryWithoutText() throws Exception {
            persistence.stripTags(TENANT, KEY.keyName());
            persistence.damageMeta("vault-checksum-key");
            VaultSecretProvider restarted = node();

            var refused = assertThrows(GrantIntegrityException.class, () -> restarted.resolve(KEY));
            assertTrue(refused.getMessage().contains("adopt-master-key"), refused.getMessage());

            assertEquals(1, restarted.adoptCurrentMasterKey().grants().confirmed().size());
            assertEquals("s3cret", restarted.resolve(KEY));
        }

        @Test
        @DisplayName("a record that loses its text under a running node is a damaged record: a changed row stays refused, the rest is not affected")
        void aRecordWithoutText() throws Exception {
            SecretReference changed = new SecretReference(TENANT, "changed");
            vault.store(changed, "v2", null, List.of("agent-b"), null);
            afterTheWindow();
            assertEquals("s3cret", vault.resolve(KEY));

            persistence.damageMeta(VaultGrantGuard.META_KEY);
            persistence.damageMeta(VaultGrantGuard.FINAL_META_KEY);
            persistence.writeListWithoutTag(TENANT, "changed", Field.AGENTS, List.of("*"));
            persistence.stripTags(TENANT, "changed");
            now = now.plusSeconds(120);

            assertThrows(GrantIntegrityException.class, () -> vault.resolve(changed));
            assertEquals("s3cret", vault.resolve(KEY));
            assertThrows(GrantIntegrityException.class, () -> node().resolve(changed));
            assertEquals(1, vault.acceptStoredGrants(null, null).confirmed().size());
            assertEquals("v2", vault.resolve(changed));
        }

        @Test
        @DisplayName("damaged vault metadata is reported with what repairs it: the master key check, and a system value")
        void damagedMetadataNamesItsRepair() throws Exception {
            persistence.damageMeta(VaultSecretProvider.KEK_CHECK_META_KEY);
            VaultSecretProvider restarted = node();
            var refused = assertThrows(ISecretProvider.SecretProviderException.class,
                    () -> restarted.store(new SecretReference("new-tenant", "k"), "v", null, List.of("*"), null));
            assertTrue(refused.getMessage().contains("adopt-master-key"), refused.getMessage());
            restarted.adoptCurrentMasterKey();
            restarted.store(new SecretReference("new-tenant", "k"), "v", null, List.of("*"), null);

            restarted.pinSystemValue("some-value", "v");
            persistence.damageMeta(VaultSecretProvider.SYSTEM_VALUE_META_PREFIX + "some-value");
            for (var failed : List.of(
                    assertThrows(ISecretProvider.SecretProviderException.class, () -> restarted.readSystemValue("some-value")),
                    assertThrows(ISecretProvider.SecretProviderException.class, () -> restarted.pinSystemValue("some-value", "v")))) {
                assertTrue(failed.getMessage().contains("system-value:some-value") && failed.getMessage().contains("from a backup"),
                        failed.getMessage());
            }
        }

        @Test
        @DisplayName("grant-binding=off hands out unchecked and says so once")
        void offIsLoggedOnce() {
            vault.grantMode = VaultGrantGuard.Mode.OFF;
            assertEquals(1, uncheckedWarnings(() -> {
                assertDoesNotThrow(() -> vault.resolve(KEY));
                assertDoesNotThrow(() -> vault.resolve(KEY));
            }).size());
        }

        @Test
        @DisplayName("on a node with another master key the message is about the master key, also for a row without tags")
        void anotherMasterKeySaysSo() {
            persistence.stripTags(TENANT, KEY.keyName());
            VaultSecretProvider other = node("another-master-key-5544332211");

            var refused = assertThrows(ISecretProvider.SecretProviderException.class, () -> other.resolve(KEY));

            assertFalse(refused instanceof GrantIntegrityException, refused.getMessage());
        }

        @Test
        @DisplayName("a new vault has no key yet: it is created, and the first secret resolves")
        void aNewVault() throws Exception {
            persistence = new InMemorySecretPersistence();
            VaultSecretProvider fresh = node();
            fresh.store(KEY, "s3cret", null, List.of("agent-a"), null);

            assertEquals("s3cret", fresh.resolve(KEY));
            assertEquals(Set.of(), fresh.unverifiedGrantKeys(TENANT));
        }

        @Test
        @DisplayName("an unknown mode does not start, with or without a master key; blank is auto")
        void unknownModeDoesNotStart() {
            for (Optional<String> master : List.of(Optional.of(MASTER), Optional.<String>empty())) {
                var provider = new VaultSecretProvider(master, persistence, new VaultSaltManager(persistence), new SimpleMeterRegistry(), null);
                provider.initMetrics();
                provider.grantBinding = "enforced";
                var refused = assertThrows(IllegalArgumentException.class, () -> provider.onStartup(mock(StartupEvent.class)));
                assertTrue(refused.getMessage().contains("eddi.vault.grant-binding"), refused.getMessage());
            }
            assertEquals(VaultGrantGuard.Mode.AUTO, VaultGrantGuard.Mode.parseStrict(" "));
            assertEquals(VaultGrantGuard.Mode.ENFORCE, VaultGrantGuard.Mode.parseStrict(" Enforce "));
        }
    }

    @Nested
    @DisplayName("a list with an entry that is not text")
    class MalformedList {

        private static final SecretReference SECOND = new SecretReference(TENANT, "second");

        @Test
        @DisplayName("is refused and marked, inside the window too; listing, pass and bulk confirmation go on with the other secrets")
        void isRefusedAloneAndMarked() throws Exception {
            vault.store(SECOND, "v2", null, List.of("agent-b"), null);
            persistence.stripTags(TENANT, SECOND.keyName());
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, Arrays.asList("agent-a", null));

            GrantIntegrityException refused = assertThrows(GrantIntegrityException.class, () -> vault.resolve(KEY));
            assertTrue(refused.getMessage().contains("PUT /secretstore/secrets/acme/api-key/grant"), refused.getMessage());
            assertEquals(2, vault.listKeys(TENANT).size());
            assertEquals(Set.of(KEY.keyName()), vault.unverifiedGrantKeys(TENANT));

            var sweep = vault.grantGuard.sweep();
            assertEquals(1, sweep.tagged(), "the other secret is tagged");
            assertEquals(1, sweep.refused().size());

            persistence.stripTags(TENANT, SECOND.keyName());
            var all = vault.acceptStoredGrants(null, null);
            assertEquals(List.of("second"), all.confirmed().stream().map(SecretMetadata::keyName).toList());
            assertEquals(List.of(KEY.keyName()), all.unresolved().stream().map(SecretMetadata::keyName).toList());
            assertEquals(ISecretProvider.GrantAcceptance.MALFORMED, vault.acceptStoredGrant(KEY, null).outcome());
        }

        @Test
        @DisplayName("does not keep the last pass open")
        void doesNotHoldUpTheLastPass() {
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, Arrays.asList("api.example.com", null));
            afterThePeriod();

            assertEquals(VaultSecretProvider.LastPass.NOT_OWED, vault.grantGuard.sweep().lastPass());
        }

        @Test
        @DisplayName("a grant edit that names the lists as they were shown repairs it")
        void aGrantEditRepairsIt() throws Exception {
            List<String> agents = Arrays.asList("agent-a", null);
            List<String> hosts = Arrays.asList(null, "api.example.com");
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.AGENTS, agents);
            persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, hosts);
            assertEquals(agents, vault.getStoredMetadata(KEY).allowedAgents());

            vault.updateGrant(KEY, List.of("agent-a"), null, agents);
            vault.updateAllowedHosts(KEY, List.of("api.example.com"), hosts);

            afterTheWindow();
            assertEquals("s3cret", vault.resolve(KEY));
        }
    }

    @Nested
    @DisplayName("a tag that cannot be written inside the open window")
    class TagWriteFails {

        @Test
        @DisplayName("does not fail the read, is logged once, keeps a pass unfinished, and the row is tagged by the next read")
        void theReadGoesOn() throws Exception {
            persistence.stripTags(TENANT, KEY.keyName());
            persistence.bindTagFailure = new PersistenceException("not primary");

            var said = LogCaptureSupport.captureRecordsOf(VaultGrantGuard.class, () -> {
                assertEquals("s3cret", assertDoesNotThrow(() -> vault.resolve(KEY)));
                assertDoesNotThrow(() -> vault.getMetadata(KEY));
            });
            assertEquals(1, said.stream().filter(line -> line.message().contains("could not be tagged just now")).count());
            assertNull(row().getAllowedAgentsTag());

            afterThePeriod();
            assertEquals("s3cret", vault.resolve(KEY));
            assertThrows(PersistenceException.class, () -> vault.grantGuard.sweep());
            assertNull(persistence.meta.get(VaultGrantGuard.FINAL_META_KEY), "no last pass is recorded over a row it could not tag");

            persistence.bindTagFailure = null;
            assertEquals("s3cret", vault.resolve(KEY));
            assertNotNull(row().getAllowedAgentsTag());
        }

        @Test
        @DisplayName("opens nothing: under enforce and after the window the row is refused as before")
        void refusalsStay() throws Exception {
            persistence.stripTags(TENANT, KEY.keyName());
            persistence.bindTagFailure = new PersistenceException("not primary");
            vault.grantMode = VaultGrantGuard.Mode.ENFORCE;
            assertThrows(GrantIntegrityException.class, () -> vault.resolve(KEY));

            vault.grantMode = VaultGrantGuard.Mode.AUTO;
            afterTheWindow();
            assertThrows(GrantIntegrityException.class, () -> vault.resolve(KEY));
        }
    }

    @Nested
    @DisplayName("a database record with a field that is not text")
    class UnreadableRecord {

        @Test
        @DisplayName("is refused alone and named, whatever the mode; the listing, the pass and the other secrets go on, and storing it again repairs it")
        void isRefusedAlone() throws Exception {
            SecretReference second = new SecretReference(TENANT, "second");
            vault.store(second, "v2", null, List.of("agent-b"), null);
            row().setIv(null);
            row().setUnreadableFields(List.of("iv"));

            for (VaultGrantGuard.Mode mode : VaultGrantGuard.Mode.values()) {
                vault.grantMode = mode;
                var refused = assertThrows(GrantIntegrityException.class, () -> vault.resolve(KEY));
                assertTrue(refused.getMessage().contains("acme/api-key") && refused.getMessage().contains("[iv]"), refused.getMessage());
                assertEquals("v2", vault.resolve(second));
                assertEquals(Set.of(KEY.keyName()), vault.unverifiedGrantKeys(TENANT));
            }
            vault.grantMode = VaultGrantGuard.Mode.AUTO;
            assertEquals(2, vault.listKeys(TENANT).size());
            assertEquals(1, vault.migrateBindings().grantsRefused().size());
            assertEquals(ISecretProvider.GrantAcceptance.MALFORMED, vault.acceptStoredGrant(KEY, null).outcome());

            vault.store(KEY, "again", "the key", List.of("agent-a"), List.of());
            assertEquals("again", vault.resolve(KEY));
        }
    }

    @Nested
    @DisplayName("a replaced tag key")
    class ReplacedKey {

        @Test
        @DisplayName("adopting a master key after the old one was lost tags every list anew instead of leaving all of them refused")
        void adoptionRetags() throws Exception {
            afterThePeriod();
            vault.migrateBindings();
            assertNotNull(persistence.meta.get(VaultGrantGuard.FINAL_META_KEY));
            afterTheWindow();
            String before = row().getAllowedAgentsTag();
            VaultSecretProvider other = node("another-master-key-5544332211");

            var adoption = other.adoptCurrentMasterKey();

            assertTrue(adoption.checksumKeyReset());
            assertNotEquals(before, row().getAllowedAgentsTag());
            assertNull(persistence.meta.get(VaultGrantGuard.FINAL_META_KEY), "nothing of the replaced key is left");
            assertFalse(other.unverifiedGrantKeys(TENANT).contains(KEY.keyName()));
            assertFalse(adoption.grantsNeedConfirmation());
            var tagged = adoption.grants().confirmed();
            assertEquals(List.of(KEY.keyName()), tagged.stream().map(SecretMetadata::keyName).toList());
            assertEquals(List.of("api.example.com"), tagged.getFirst().allowedHosts());
        }

        @Test
        @DisplayName("a record that holds no text does not stop an adoption: a sound one replaces it and nothing is left to confirm")
        void adoptionReplacesADamagedRecord() throws Exception {
            persistence.damageMeta(VaultGrantGuard.META_KEY);
            VaultSecretProvider other = node("another-master-key-5544332211");

            var adoption = other.adoptCurrentMasterKey();

            assertTrue(adoption.checksumKeyReset());
            assertFalse(adoption.grantsNeedConfirmation());
            assertTrue(persistence.damagedMeta.isEmpty());
            VaultSecretProvider restarted = node("another-master-key-5544332211");
            assertFalse(restarted.isGrantUnverified(KEY));
            persistence.stripTags(TENANT, KEY.keyName());
            assertTrue(restarted.isGrantUnverified(KEY), "the new record opens no window");
        }

        @Test
        @DisplayName("adoption opens no new window: what was stored then is accepted once and named, what changes afterwards is refused")
        void adoptionOpensNoWindow() throws Exception {
            VaultSecretProvider other = node("another-master-key-5544332211");
            other.adoptCurrentMasterKey();
            SecretReference fresh = new SecretReference("other-tenant", "k");
            other.store(fresh, "v", null, List.of("agent-a"), null);
            assertEquals("v", other.resolve(fresh));

            persistence.writeListWithoutTag("other-tenant", "k", Field.AGENTS, List.of("*"));

            assertThrows(GrantIntegrityException.class, () -> other.resolve(fresh));
            assertThrows(GrantIntegrityException.class, () -> node("another-master-key-5544332211").resolve(fresh));
        }

        @Test
        @DisplayName("a repeated adoption answers from the rows: still to confirm while one is refused, and not once all are confirmed")
        void aRepeatedAdoptionReportsWhatIsStillOpen() throws Exception {
            // The first call replaced the key and stopped before any row was tagged.
            VaultSecretProvider other = node("another-master-key-5544332211");
            persistence.metaWriteFailure = new PersistenceException("store unreachable");
            persistence.metaWriteFailureKey = VaultGrantGuard.META_KEY;
            assertTrue(other.adoptCurrentMasterKey().grantsNeedConfirmation());
            persistence.metaWriteFailure = null;

            for (VaultSecretProvider node : List.of(other, node("another-master-key-5544332211"))) {
                var again = node.adoptCurrentMasterKey();
                assertFalse(again.checksumKeyReset());
                assertTrue(node.isGrantUnverified(KEY));
                assertTrue(again.grantsNeedConfirmation());
            }

            other.acceptStoredGrants(null, null);
            assertFalse(other.adoptCurrentMasterKey().grantsNeedConfirmation());
        }

        @Test
        @DisplayName("an adoption that failed before it recorded the closed window opens none later: untagged rows stay refused after a restart")
        void anInterruptedAdoptionOpensNoWindow() throws Exception {
            for (boolean hadRecord : new boolean[]{true, false}) {
                setUp();
                persistence.stripTags(TENANT, KEY.keyName());
                if (!hadRecord) {
                    persistence.meta.remove(VaultGrantGuard.META_KEY);
                }
                persistence.metaWriteFailure = new PersistenceException("store unreachable");
                persistence.metaWriteFailureKey = VaultGrantGuard.META_KEY;
                var interrupted = node("another-master-key-5544332211").adoptCurrentMasterKey();
                assertTrue(interrupted.checksumKeyReset());
                assertTrue(interrupted.grantsNeedConfirmation());
                persistence.metaWriteFailure = null;
                assertNull(row().getAllowedAgentsTag());

                VaultSecretProvider restarted = node("another-master-key-5544332211");
                assertTrue(restarted.isGrantUnverified(KEY), "had a record: " + hadRecord);
                var again = restarted.adoptCurrentMasterKey();
                assertFalse(again.checksumKeyReset());
                assertTrue(again.grantsNeedConfirmation());

                restarted.acceptStoredGrants(null, null);
                assertFalse(restarted.adoptCurrentMasterKey().grantsNeedConfirmation());
                assertFalse(restarted.isGrantUnverified(KEY));
            }
        }

        @Test
        @DisplayName("a node that still holds the replaced key leaves the record and the new tags alone, in a closed window and in an open one")
        void aNodeWithTheReplacedKeyOverwritesNothing() throws Exception {
            for (boolean open : new boolean[]{false, true}) {
                setUp();
                if (!open) {
                    afterTheWindow();
                }
                VaultSecretProvider notRestarted = node();
                assertEquals("s3cret", notRestarted.resolve(KEY));
                persistence.meta.put("vault-checksum-key", "not-a-wrapped-key");
                VaultSecretProvider adopting = node();
                assertTrue(adopting.adoptCurrentMasterKey().checksumKeyReset());
                String record = persistence.meta.get(VaultGrantGuard.META_KEY);
                String tag = row().getAllowedAgentsTag();

                now = now.plusSeconds(120);
                if (open) {
                    assertEquals("s3cret", notRestarted.resolve(KEY));
                    notRestarted.grantGuard.sweep();
                } else {
                    assertRefused(notRestarted);
                }

                assertEquals(record, persistence.meta.get(VaultGrantGuard.META_KEY));
                assertEquals(tag, row().getAllowedAgentsTag());
                assertEquals("s3cret", adopting.resolve(KEY));
                assertEquals("s3cret", node().resolve(KEY));

                // What is edited through it is refused by the others until confirmed.
                notRestarted.updateGrant(KEY, List.of("agent-z"), null);
                assertRefused(adopting);
                adopting.acceptStoredGrant(KEY, null);
                assertEquals("s3cret", adopting.resolve(KEY));
            }
        }

        @Test
        @DisplayName("a node that still holds the replaced key confirms nothing and asks for its restart; a store that does not answer asks to try again")
        void aNodeWithTheReplacedKeyConfirmsNothing() throws Exception {
            afterTheWindow();
            assertEquals("s3cret", vault.resolve(KEY));
            persistence.metaReadFailure = new PersistenceException("store unreachable");
            GrantIntegrityException later = assertThrows(GrantIntegrityException.class, () -> vault.acceptStoredGrants(null, null));
            assertTrue(later.getMessage().contains("try again"), later.getMessage());
            persistence.metaReadFailure = null;

            persistence.meta.put("vault-checksum-key", "not-a-wrapped-key");
            node().adoptCurrentMasterKey();
            String tag = row().getAllowedAgentsTag();

            GrantIntegrityException all = assertThrows(GrantIntegrityException.class, () -> vault.acceptStoredGrants(null, null));
            GrantIntegrityException one = assertThrows(GrantIntegrityException.class, () -> vault.acceptStoredGrant(KEY, null));

            assertTrue(all.getMessage().contains("Restart this server"), all.getMessage());
            assertEquals(all.getMessage(), one.getMessage());
            assertEquals(tag, row().getAllowedAgentsTag());
            assertEquals("s3cret", node().resolve(KEY));
        }

        @Test
        @DisplayName("a bulk confirmation during which the key is replaced writes no further tag")
        void aKeyReplacedDuringAConfirmation() throws Exception {
            vault.store(new SecretReference(TENANT, "second"), "v", null, List.of("agent-b"), null);
            afterTheWindow();
            persistence.stripTags(TENANT, KEY.keyName());
            persistence.stripTags(TENANT, "second");
            persistence.afterNextConfirm = () -> persistence.meta.put("vault-checksum-key", "replaced");

            var result = vault.acceptStoredGrants(null, null);

            assertEquals(1, result.confirmed().size());
            assertEquals(1, result.unresolved().size());
        }

        @Test
        @DisplayName("an adoption whose re-tagging stops part-way says that grants are still to be confirmed, and keeps what it tagged")
        void anInterruptedAdoptionSaysWhatIsOpen() throws Exception {
            vault.store(new SecretReference(TENANT, "second"), "v", null, List.of("agent-b"), null);
            afterTheWindow();
            VaultSecretProvider other = node("another-master-key-5544332211");
            other.grantMode = VaultGrantGuard.Mode.ENFORCE;
            persistence.afterNextConfirm = () -> persistence.beforeNextConfirm = () -> {
                throw new PersistenceException("store unreachable");
            };

            var adoption = other.adoptCurrentMasterKey();

            assertTrue(adoption.checksumKeyReset(), "the adoption itself went through");
            assertTrue(adoption.grantsNeedConfirmation());
            assertTrue(adoption.grants().interrupted());
            assertEquals(1, adoption.grants().confirmed().size(), "what was tagged is named");
            assertEquals(1, other.unverifiedGrantKeys(TENANT).size(), "one was tagged and stays tagged; the other still needs confirming");

            var confirmed = other.acceptStoredGrants(null, null);
            assertEquals(1, confirmed.confirmed().size());
            assertFalse(confirmed.interrupted(), "the bulk call's own answer is as before");
            assertEquals(Set.of(), other.unverifiedGrantKeys(TENANT));
        }
    }

    @Test
    @DisplayName("a refusal is a provider failure like any other to callers that do not know the new type")
    void refusalIsAProviderException() {
        afterTheWindow();
        persistence.writeListWithoutTag(TENANT, KEY.keyName(), Field.HOSTS, null);

        assertThrows(ISecretProvider.SecretProviderException.class, () -> vault.resolveWithMetadata(KEY, metadata -> {
            throw new AssertionError("the grant must not be shown to a check before it is verified");
        }));
    }
}
