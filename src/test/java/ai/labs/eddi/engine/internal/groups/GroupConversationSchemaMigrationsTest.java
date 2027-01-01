/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupEmailGateLostException;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link GroupConversationSchemaMigrations} (Wave 0, F6). Fixture
 * documents are constructed at explicit version numbers; the key-less fixtures
 * go through Jackson because the field-initialiser semantics under
 * deserialization are exactly what is under test — every pre-F6 production
 * document has no {@code schemaVersion} key.
 *
 * @author tests
 */
class GroupConversationSchemaMigrationsTest {

    private GroupConversation gc(int schemaVersion) {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setSchemaVersion(schemaVersion);
        return gc;
    }

    /**
     * The case that is every document in production: written before F6 existed, so
     * the stored JSON has no {@code schemaVersion} key at all. Jackson runs the
     * no-arg constructor and leaves the field initialiser standing — so the
     * initialiser IS the version such a document claims. It must be the legacy
     * floor ({@code 1}), not {@code CURRENT_SCHEMA_VERSION}: a key-less document
     * claiming current makes {@code prepareForResume}'s ladder run zero iterations
     * on exactly the documents it exists for.
     */
    @Test
    void documentWithoutVersionKey_claimsLegacyVersionNotCurrent() throws Exception {
        var legacy = new ObjectMapper().readValue("{}", GroupConversation.class);

        assertEquals(1, legacy.getSchemaVersion(),
                "a stored document with no schemaVersion key predates F6 and must claim the legacy floor, "
                        + "so the migration ladder walks every hop instead of zero");
    }

    @Test
    void documentWithoutVersionKey_isMigratedForwardOnResume() throws Exception {
        var legacy = new ObjectMapper().readValue("{}", GroupConversation.class);

        var result = GroupConversationSchemaMigrations.prepareForResume(legacy);

        assertEquals(GroupConversation.UNGATED_SCHEMA_VERSION, result.getSchemaVersion());
    }

    private GroupConversation mailDiscussion(int schemaVersion, boolean ofACadence) {
        var gc = gc(schemaVersion);
        gc.setOrigin(TurnOrigin.EMAIL);
        gc.setRequiresGroupLease(ofACadence);
        return gc;
    }

    /** Stored before discussions carried a gate: it would run on ungated. */
    @Test
    void mailCadenceDiscussionWithoutAGate_failsClosed() throws Exception {
        assertEquals(EmailApprovalGate.failClosedCarried(),
                GroupConversationSchemaMigrations.prepareForResume(mailDiscussion(7, true)).getEmailApprovalGate());
        assertEquals(EmailApprovalGate.failClosedCarried(),
                GroupConversationSchemaMigrations.prepareForResume(mailDiscussion(10, true)).getEmailApprovalGate(), "10 is older than the gate");
    }

    @Test
    void discussionsThatHaveNoGateOnPurpose_getNone() throws Exception {
        assertNull(GroupConversationSchemaMigrations.prepareForResume(mailDiscussion(7, false)).getEmailApprovalGate(),
                "a GROUP target or a delegation has no gate by design");
        assertNull(GroupConversationSchemaMigrations.prepareForResume(mailDiscussion(11, true)).getEmailApprovalGate());
        var byAPerson = gc(7);
        byAPerson.setRequiresGroupLease(true);
        assertNull(GroupConversationSchemaMigrations.prepareForResume(byAPerson).getEmailApprovalGate());
    }

    @Test
    void prepareForResume_currentVersion_noOpReturnsSameVersion() throws Exception {
        var gc = gc(GroupConversation.CURRENT_SCHEMA_VERSION);
        gc.setEmailApprovalGate(EmailApprovalGate.failClosedCarried());

        var result = GroupConversationSchemaMigrations.prepareForResume(gc);

        assertEquals(GroupConversation.CURRENT_SCHEMA_VERSION, result.getSchemaVersion());
    }

    /**
     * {@code inheritedMaxTurns} is a resume-consumed cap (v6): a pod that predates
     * it must refuse such a document rather than resume the child under its own,
     * looser limit — so the version has to be above the last one that lacked it.
     */
    @Test
    void inheritedMaxTurnsDocuments_claimAVersionAboveFive() throws Exception {
        var child = gc(GroupConversation.UNGATED_SCHEMA_VERSION);
        child.setInheritedMaxTurns(7);

        assertTrue(child.getSchemaVersion() > 5, "a v5 pod must see a document carrying inheritedMaxTurns as newer than it understands");
        var result = GroupConversationSchemaMigrations.prepareForResume(child);
        assertEquals(7, result.getInheritedMaxTurns(), "resuming on this version keeps the inherited cap");
    }

    /**
     * The two team-cadence fields riding v6: both survive the document's JSON round
     * trip, and a document carrying them claims a version a released (v5) pod
     * refuses.
     */
    @Test
    void cadenceRunFields_surviveTheRoundTripAndClaimAVersionAboveFive() throws Exception {
        var gc = gc(GroupConversation.UNGATED_SCHEMA_VERSION);
        gc.setRequiresGroupLease(true);
        gc.setState(GroupConversation.GroupConversationState.CLOSED);
        gc.setClosedFromState(GroupConversation.GroupConversationState.COMPLETED);
        var mapper = new ObjectMapper().findAndRegisterModules();

        var read = mapper.readValue(mapper.writeValueAsString(gc), GroupConversation.class);

        assertTrue(read.isRequiresGroupLease());
        assertEquals(GroupConversation.GroupConversationState.COMPLETED, read.getClosedFromState());
        assertTrue(read.getSchemaVersion() > 5, "a v5 pod must refuse a document carrying the cadence fields");
    }

    /**
     * {@code attachmentSelectors} is resume-consumed (v7): a pod that predates it
     * re-saves a paused document without the list, and the resumed leg then
     * rebuilds a part as the whole file. Such a pod (v6) must refuse the document.
     */
    @Test
    void attachmentSelectorDocuments_claimAVersionAboveSix() throws Exception {
        var gc = gc(GroupConversation.UNGATED_SCHEMA_VERSION);
        gc.setAttachmentSelectors(new ArrayList<>());

        assertTrue(gc.getSchemaVersion() > 6, "a v6 pod must see a document carrying attachmentSelectors as newer than it understands");
        var result = GroupConversationSchemaMigrations.prepareForResume(gc(6));
        assertEquals(GroupConversation.UNGATED_SCHEMA_VERSION, result.getSchemaVersion(), "a v6 document rides the identity hop");
        assertNull(result.getAttachmentSelectors(), "and has no list: it rebuilds as it did before");
    }

    /**
     * {@code memberShares} is resume-consumed (v9): a build of v8, which has
     * {@code delegated} but not this list, re-saves a paused document without it
     * and loses the pending deliveries. Such a pod must refuse the document.
     */
    @Test
    void memberShareDocuments_claimAVersionAboveEight() throws Exception {
        var result = GroupConversationSchemaMigrations.prepareForResume(gc(8));
        assertTrue(result.getSchemaVersion() > 8, "a v8 pod must see a document carrying memberShares as newer than it understands");
        assertEquals(GroupConversation.UNGATED_SCHEMA_VERSION, result.getSchemaVersion(), "a v8 document rides the identity hop");
        assertNull(result.getMemberShares(), "and has no shares");
    }

    /**
     * {@code a2aPeer} is resume-consumed (v10): a build of v9 re-saves a peer's
     * paused discussion without it, and members started afterwards get a document
     * library. Such a pod must refuse the document.
     */
    @Test
    void a2aPeerDocuments_claimAVersionAboveNine() throws Exception {
        var result = GroupConversationSchemaMigrations.prepareForResume(gc(9));
        assertTrue(result.getSchemaVersion() > 9, "a v9 pod must see a document carrying a2aPeer as newer than it understands");
        assertEquals(GroupConversation.UNGATED_SCHEMA_VERSION, result.getSchemaVersion(), "a v9 document rides the identity hop");
        assertFalse(result.isA2aPeer(), "and has no mark");
    }

    /**
     * {@code emailApprovalGate} is resume-consumed (v11): a build of v10 re-saves a
     * gated discussion without it, and the resumed leg's member turns run ungated.
     * Such a pod must refuse the document.
     */
    @Test
    void emailGateDocuments_claimAVersionAboveTen() throws Exception {
        var gated = gc(10);
        gated.setEmailApprovalGate(EmailApprovalGate.failClosedCarried());
        var result = GroupConversationSchemaMigrations.prepareForResume(gated);
        assertEquals(12, result.getSchemaVersion(), "above v10, which drops the gate, and above v11, which does not mark it");
        assertEquals(EmailApprovalGate.failClosedCarried(), result.getEmailApprovalGate());
    }

    /**
     * Builds from main stored every new discussion at version 11, gated or not. One
     * without a gate is a normal discussion and must go on; one with a gate moves
     * to the version that marks it.
     */
    @Test
    void versionElevenDocuments_goOnWithoutAGateAndAreMarkedWithOne() throws Exception {
        var plain = GroupConversationSchemaMigrations.prepareForResume(gc(11));
        assertEquals(11, plain.getSchemaVersion());
        assertNull(plain.getEmailApprovalGate());

        var gated = gc(11);
        gated.setEmailApprovalGate(EmailApprovalGate.failClosedCarried());
        var marked = GroupConversationSchemaMigrations.prepareForResume(gated);
        assertEquals(12, marked.getSchemaVersion());
        var lost = gc(marked.getSchemaVersion());
        assertThrows(GroupEmailGateLostException.class, () -> GroupConversationSchemaMigrations.prepareForResume(lost),
                "from here on a dropped gate shows");
    }

    /**
     * A version 12 document without a gate was re-saved by a pod that dropped it:
     * nothing may resume it, or its members run ungated.
     */
    @Test
    void documentThatLostItsEmailGate_isRefusedWithTheReason() {
        var lost = gc(GroupConversation.EMAIL_GATE_SCHEMA_VERSION);

        var ex = assertThrows(GroupEmailGateLostException.class, () -> GroupConversationSchemaMigrations.prepareForResume(lost));

        assertEquals(GroupEmailGateLostException.MESSAGE, ex.getMessage());
    }

    /** Not v12, which only a discussion with a gate claims. */
    @Test
    void ungatedDocuments_claimTheVersionThatBroughtTheGate() throws Exception {
        var result = GroupConversationSchemaMigrations.prepareForResume(gc(10));
        assertEquals(11, result.getSchemaVersion(), "10 would say that the hop to the gate is still due");
        assertNull(result.getEmailApprovalGate());
    }

    @Test
    void prepareForResume_olderVersion_migratesForwardToCurrent() throws Exception {
        // A fixture "old" document — one artificial version below current. With no
        // registered migration for that hop, the identity fallback still bumps the
        // version, per the plan's "most bumps ship an identity migration since new
        // fields default via Jackson" design.
        var gc = gc(GroupConversation.UNGATED_SCHEMA_VERSION - 1);

        var result = GroupConversationSchemaMigrations.prepareForResume(gc);

        assertEquals(GroupConversation.UNGATED_SCHEMA_VERSION, result.getSchemaVersion(),
                "an older document must resume successfully, migrated forward to the current version");
    }

    @Test
    void prepareForResume_muchOlderVersion_walksEveryHopToCurrent() throws Exception {
        var gc = gc(GroupConversation.UNGATED_SCHEMA_VERSION - 3);

        var result = GroupConversationSchemaMigrations.prepareForResume(gc);

        assertEquals(GroupConversation.UNGATED_SCHEMA_VERSION, result.getSchemaVersion());
    }

    @Test
    void prepareForResume_newerVersion_refusesWithActionableMessage() {
        var gc = gc(GroupConversation.CURRENT_SCHEMA_VERSION + 1);

        var ex = assertThrows(GroupDiscussionException.class, () -> GroupConversationSchemaMigrations.prepareForResume(gc));

        assertTrue(ex.getMessage().contains("newer version"), () -> "unexpected message: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("gc-1"), "message should name the document for operator triage");
    }

    @Test
    void prepareForResume_newerVersion_doesNotMutateTheDocument() {
        var gc = gc(GroupConversation.CURRENT_SCHEMA_VERSION + 1);

        assertThrows(GroupDiscussionException.class, () -> GroupConversationSchemaMigrations.prepareForResume(gc));

        assertEquals(GroupConversation.CURRENT_SCHEMA_VERSION + 1, gc.getSchemaVersion(),
                "a refused document must be left exactly as it was — no partial migration applied");
    }
}
