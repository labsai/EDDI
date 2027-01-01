/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces;

import ai.labs.eddi.configs.descriptors.ConfigResourceTypes;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.DescriptorModifyStub;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceGrant;
import ai.labs.eddi.configs.descriptors.model.ResourceVisibility;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.OwnershipValidator;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.event.Event;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.security.Principal;
import java.util.Optional;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Sharing has two properties worth defending: it reaches the whole graph
 * beneath an agent, and it stops at resources the sharer does not own.
 */
class ResourceSharingServiceTest {

    private static final String AGENT = "agent0000000000000000";
    private static final String OWNED_CHILD = "child0000000000000000";
    private static final String BORROWED_CHILD = "borrow000000000000000";

    private IDocumentDescriptorStore store;
    private ResourceAccessGuard accessGuard;
    private ConfigGraphResolver graphResolver;
    private Event<SharingChangedEvent> sharingChanged;
    private ResourceSharingService service;
    private Map<String, DocumentDescriptor> descriptors;

    private static DocumentDescriptor descriptor(String owner) {
        DocumentDescriptor d = new DocumentDescriptor();
        d.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/0123456789abcdef01234567?version=1"));
        d.setOwnerId(owner);
        d.setSpaceId(Subjects.personalSpace(owner));
        d.setVisibility(ResourceVisibility.space.wireName());
        return DescriptorAccess.rebuildIndex(d);
    }

    @BeforeEach
    void setUp() throws Exception {
        descriptors = new HashMap<>();
        descriptors.put(AGENT, descriptor("alice"));
        descriptors.put(OWNED_CHILD, descriptor("alice"));
        descriptors.put(BORROWED_CHILD, descriptor("bob"));

        store = mock(IDocumentDescriptorStore.class);
        // Every ResourceSharingService path — describe() included — loads through
        // loadOrNull: getCurrentResourceId, then readDescriptor(id, version). The
        // version is resolved explicitly so a write can go back to the version it
        // read. readCurrentDescriptor is the *guard's* read (ResourceAccessGuard is
        // its only caller in this package) and the guard is mocked here, so nothing
        // in this fixture reaches that stub. This comment used to claim the opposite
        // and sent a reviewer after the store-failure stub below, which is correctly
        // on readDescriptor: injecting the failure on readCurrentDescriptor would
        // make that test pass without ever reaching the code it names.
        when(store.readCurrentDescriptor(anyString())).thenAnswer(i -> {
            var d = descriptors.get(i.<String>getArgument(0));
            if (d == null) {
                throw new IResourceStore.ResourceNotFoundException("none");
            }
            return d;
        });
        when(store.readDescriptor(anyString(), anyInt())).thenAnswer(i -> {
            var d = descriptors.get(i.<String>getArgument(0));
            if (d == null) {
                throw new IResourceStore.ResourceNotFoundException("none");
            }
            return d;
        });
        when(store.getCurrentResourceId(anyString())).thenAnswer(i -> {
            if (!descriptors.containsKey(i.<String>getArgument(0))) {
                throw new IResourceStore.ResourceNotFoundException("none");
            }
            return new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return i.getArgument(0);
                }

                @Override
                public Integer getVersion() {
                    return 1;
                }
            };
        });

        DescriptorModifyStub.applyChanges(store);

        accessGuard = mock(ResourceAccessGuard.class);
        when(accessGuard.currentPrincipal()).thenReturn("alice");
        // Alice owns the agent and one child; the other child is only lent to her.
        when(accessGuard.canAccess(any(), eq(AccessLevel.OWN)))
                .thenAnswer(i -> "alice".equals(i.<DocumentDescriptor>getArgument(0).getOwnerId()));
        doAnswer(i -> {
            DocumentDescriptor d = descriptors.get(i.<String>getArgument(0));
            if (d != null && !"alice".equals(d.getOwnerId())) {
                throw new ForbiddenException("not owner");
            }
            return null;
        }).when(accessGuard).requireAccess(anyString(), eq(AccessLevel.OWN), anyString());
        // Sharing writes ask the structural question
        // (ResourceAccessGuard.mayManageSharing);
        // the same answers as above: Alice owns what she owns, nothing else.
        when(accessGuard.mayManageSharing(any())).thenAnswer(i -> {
            DocumentDescriptor d = i.getArgument(0);
            return d != null && "alice".equals(d.getOwnerId());
        });
        doAnswer(i -> {
            DocumentDescriptor d = descriptors.get(i.<String>getArgument(0));
            if (d != null && !"alice".equals(d.getOwnerId())) {
                throw new ForbiddenException("not owner");
            }
            return null;
        }).when(accessGuard).requireMayManageSharing(anyString(), anyString());

        graphResolver = mock(ConfigGraphResolver.class);
        when(graphResolver.referencedResourceIds(AGENT)).thenReturn(Set.of(OWNED_CHILD, BORROWED_CHILD));

        @SuppressWarnings("unchecked")
        Event<SharingChangedEvent> event = mock(Event.class);
        sharingChanged = event;
        service = new ResourceSharingService(store, accessGuard, graphResolver, mock(UserDirectory.class), null, sharingChanged,
                ConfigResourceTypes.of("agent", "ai.labs.agent", "ai.labs.workflow"));
    }

    private ResourceAccessGuard realGuardFor(String principal, WorkspaceSettings settings) {
        SecurityIdentity identity = mock(SecurityIdentity.class);
        when(identity.isAnonymous()).thenReturn(false);
        Principal named = mock(Principal.class);
        when(named.getName()).thenReturn(principal);
        when(identity.getPrincipal()).thenReturn(named);
        return new ResourceAccessGuard(identity, new OwnershipValidator(settings.isStampingOwnership()), new SpaceContext(identity, settings),
                settings, store);
    }

    private ResourceSharingService serviceWith(ResourceAccessGuard guard) {
        return new ResourceSharingService(store, guard, graphResolver, mock(UserDirectory.class), null, sharingChanged,
                ConfigResourceTypes.of("agent", "ai.labs.agent", "ai.labs.workflow"));
    }

    /**
     * With the guard mocked, its ownership stubs answer alike for
     * {@code requireAccess(OWN)} and {@code requireMayManageSharing}, so the tests
     * below cannot tell which of the two the service asks. A real guard with
     * enforcement off can: there every caller holds {@code OWN} on everything, and
     * only the structural question still says no.
     */
    @Test
    @DisplayName("with a real guard and enforcement off, sharing stays the owner's while OWN is everyone's")
    void enforcementOff_sharingStaysTheOwners() throws Exception {
        var settings = new WorkspaceSettings(false, true, "groups", WorkspaceSettings.LEGACY_SHARED, Optional.empty());
        settings.validate();

        // Mallory holds OWN on Alice's agent, as everyone does while not enforced...
        ResourceAccessGuard mallory = realGuardFor("mallory", settings);
        assertDoesNotThrow(() -> mallory.requireAccess(AGENT, AccessLevel.OWN, "agent"));
        assertTrue(mallory.canAccess(descriptors.get(AGENT), AccessLevel.OWN));
        // ...and still cannot change who may reach it.
        ResourceSharingService asMallory = serviceWith(mallory);
        assertThrows(ForbiddenException.class, () -> asMallory.share(AGENT, Subjects.user("mallory"), AccessLevel.OWN, false));
        assertThrows(ForbiddenException.class, () -> asMallory.revoke(AGENT, Subjects.user("carol"), false));
        assertThrows(ForbiddenException.class, () -> asMallory.setVisibility(AGENT, ResourceVisibility.published, false));
        assertNull(grantFor(descriptors.get(AGENT), Subjects.user("mallory")));
        verify(store, never()).modifyDescriptor(any(), any(), any(), any());

        // Alice owns the agent. She holds OWN on Bob's resource too, like everyone, but
        // her cascade leaves it as it was.
        ResourceAccessGuard alice = realGuardFor("alice", settings);
        assertTrue(alice.canAccess(descriptors.get(BORROWED_CHILD), AccessLevel.OWN));
        var result = serviceWith(alice).share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, true);

        assertTrue(result.updatedIds().contains(AGENT), "the owner may share her own");
        assertTrue(result.updatedIds().contains(OWNED_CHILD));
        assertTrue(result.skippedIds().contains(BORROWED_CHILD), "another owner's cascade target is skipped");
        assertNull(grantFor(descriptors.get(BORROWED_CHILD), Subjects.user("carol")));
        assertEquals(AccessLevel.VIEW, grantFor(descriptors.get(AGENT), Subjects.user("carol")));
    }

    @Test
    @DisplayName("a written sharing change is announced, so ownership-derived caches drop it at once")
    void sharingChangeFiresEvent() {
        service.setVisibility(AGENT, ResourceVisibility.published, false);

        ArgumentCaptor<SharingChangedEvent> fired = ArgumentCaptor.forClass(SharingChangedEvent.class);
        verify(sharingChanged).fire(fired.capture());
        assertEquals(List.of(AGENT), fired.getValue().resourceIds());
    }

    @Test
    @DisplayName("nothing written, nothing announced")
    void noChangeNoEvent() {
        service.revoke("0000000000000000000000ff", Subjects.user("carol"), false);

        verifyNoInteractions(sharingChanged);
    }

    @Test
    @DisplayName("sharing an agent reaches the resources it references")
    void sharingCascades() {
        var result = service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, true);

        assertTrue(result.updatedIds().contains(AGENT));
        assertTrue(result.updatedIds().contains(OWNED_CHILD),
                "an agent shared without its config graph is a name pointing at documents the recipient cannot open");
        assertEquals(AccessLevel.VIEW, grantFor(descriptors.get(OWNED_CHILD), Subjects.user("carol")));
    }

    @Test
    @DisplayName("a skipped resource the caller cannot even view is reported without its name")
    void skippedUnreadableResourceHidesItsName() {
        descriptors.get(BORROWED_CHILD).setName("Bob's private agent");
        when(accessGuard.canAccess(any(), eq(AccessLevel.VIEW)))
                .thenAnswer(i -> "alice".equals(i.<DocumentDescriptor>getArgument(0).getOwnerId()));

        var result = service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, true);

        var skipped = result.skipped().stream().filter(t -> t.id().equals(BORROWED_CHILD)).findFirst().orElseThrow();
        assertNull(skipped.name());
    }

    @Test
    @DisplayName("a skipped resource the caller may view keeps its name")
    void skippedViewableResourceKeepsItsName() {
        descriptors.get(BORROWED_CHILD).setName("Shared with alice");
        when(accessGuard.canAccess(any(), eq(AccessLevel.VIEW))).thenReturn(true);

        var result = service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, true);

        var skipped = result.skipped().stream().filter(t -> t.id().equals(BORROWED_CHILD)).findFirst().orElseThrow();
        assertEquals("Shared with alice", skipped.name());
    }

    @Test
    @DisplayName("a referenced resource the sharer does not own is skipped, not silently widened")
    void doesNotResharePassOnBorrowedAccess() {
        var result = service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, true);

        assertTrue(result.skippedIds().contains(BORROWED_CHILD));
        assertFalse(result.updatedIds().contains(BORROWED_CHILD));
        assertEquals(null, grantFor(descriptors.get(BORROWED_CHILD), Subjects.user("carol")),
                "you cannot pass on access you were only lent");
    }

    @Test
    @DisplayName("cascade=false touches exactly the named resource")
    void noCascade() {
        var result = service.share(AGENT, Subjects.user("carol"), AccessLevel.USE, false);

        assertEquals(List.of(AGENT), result.updatedIds());
        verify(graphResolver, never()).referencedResourceIds(anyString());
    }

    @Test
    @DisplayName("re-sharing replaces the level rather than accumulating a second grant")
    void regrantReplaces() {
        service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, false);
        service.share(AGENT, Subjects.user("carol"), AccessLevel.USE, false);

        List<ResourceGrant> grants = descriptors.get(AGENT).getGrants();
        assertEquals(1, grants.stream().filter(g -> Subjects.user("carol").equals(g.getSubject())).count(),
                "a duplicate grant would make one revoke insufficient to actually revoke");
        assertEquals(AccessLevel.USE, grantFor(descriptors.get(AGENT), Subjects.user("carol")));
    }

    @Test
    @DisplayName("revoking removes the grant across the graph")
    void revokeCascades() {
        service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, true);
        service.revoke(AGENT, Subjects.user("carol"), true);

        assertEquals(null, grantFor(descriptors.get(AGENT), Subjects.user("carol")));
        assertEquals(null, grantFor(descriptors.get(OWNED_CHILD), Subjects.user("carol")));
    }

    /**
     * Finding c2. {@code ResourceStoreException} is the store's I/O failure type —
     * a MongoDB failover, an exhausted PostgreSQL pool — not an access decision,
     * and by the time the loader runs {@code accessGuard.requireAccess} has already
     * settled the authorization question. Translating it into
     * {@link ForbiddenException} told an operator during an outage that they were
     * not allowed to view the sharing state of a resource they in fact own, and
     * kept the outage out of any monitoring keyed on 5xx.
     */
    @Test
    @DisplayName("a store failure is reported as unavailable, not as forbidden")
    void storeFailureIsNotAnAccessDenial() throws Exception {
        when(store.readDescriptor(eq(AGENT), anyInt()))
                .thenThrow(new IResourceStore.ResourceStoreException("connection pool exhausted"));

        assertThrows(ServiceUnavailableException.class, () -> service.describe(AGENT));
    }

    @Test
    @DisplayName("the grant list follows the structural disclosure rule, not the synthetic OWN of non-enforcement")
    void grantsFollowTheStructuralRule() {
        descriptors.get(AGENT).setGrants(List.of(new ResourceGrant(Subjects.user("bob"), "VIEW", "alice", new Date(0))));
        when(accessGuard.effectiveLevel(any())).thenReturn(AccessLevel.OWN);
        when(accessGuard.mayReadGrants(any())).thenReturn(false);

        assertTrue(service.describe(AGENT).grants().isEmpty());

        when(accessGuard.mayReadGrants(any())).thenReturn(true);
        assertEquals(1, service.describe(AGENT).grants().size());
    }

    @Test
    @DisplayName("a missing resource is still a 404")
    void missingResourceIsStillNotFound() {
        assertThrows(NotFoundException.class, () -> service.describe("does-not-exist"));
    }

    @Test
    @DisplayName("only the owner may share; EDIT is deliberately not enough")
    void nonOwnerCannotShare() {
        assertThrows(ForbiddenException.class,
                () -> service.share(BORROWED_CHILD, Subjects.user("carol"), AccessLevel.VIEW, false));
    }

    /**
     * A {@code PUT} moves the descriptor from v1 to v2 between the read and the
     * write: the grant goes to v2, the version that is live.
     */
    @Test
    @DisplayName("a share follows a descriptor that moved on while it was written")
    void shareOverAConcurrentVersionBumpReachesTheNewVersion() throws Exception {
        when(store.getCurrentResourceId(AGENT)).thenReturn(resourceId(AGENT, 1), resourceId(AGENT, 1), resourceId(AGENT, 2));
        doThrow(new IResourceStore.ResourceModifiedException("moved on")).when(store).modifyDescriptor(eq(AGENT), eq(1), any(), any());

        var result = service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, false);

        assertEquals(List.of(AGENT), result.updatedIds());
        assertEquals(AccessLevel.VIEW, grantFor(descriptors.get(AGENT), Subjects.user("carol")));
        verify(store).modifyDescriptor(eq(AGENT), eq(2), any(), eq(ChangeKind.SHARING));
    }

    @Test
    @DisplayName("a share that never catches up with the descriptor is reported as skipped, not applied")
    void shareThatNeverCatchesUpIsSkipped() throws Exception {
        doThrow(new IResourceStore.ResourceModifiedException("moved on")).when(store).modifyDescriptor(any(), any(), any(), any());

        var result = service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, false);

        assertEquals(List.of(AGENT), result.skippedIds());
        assertTrue(result.updatedIds().isEmpty());
    }

    @Test
    @DisplayName("ownership lost between the check and the write refuses the change")
    void ownershipIsDecidedAgainOnTheRowWritten() throws Exception {
        // The first read is Alice's descriptor; the row the write is applied to is
        // already Bob's. Separate objects, so a check of the one read first would
        // still pass and be seen here.
        DocumentDescriptor stored = descriptor("bob");
        doAnswer(call -> {
            UnaryOperator<DocumentDescriptor> change = call.getArgument(2);
            return change.apply(stored);
        }).when(store).modifyDescriptor(eq(AGENT), eq(1), any(), any());

        var result = service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, false);

        assertEquals(List.of(AGENT), result.skippedIds());
        assertNull(grantFor(stored, Subjects.user("carol")));
        assertNull(grantFor(descriptors.get(AGENT), Subjects.user("carol")));
    }

    private static IResourceStore.IResourceId resourceId(String id, int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    @Test
    @DisplayName("every write rebuilds the access index, or the change never reaches a listing")
    void writesRebuildTheIndex() throws Exception {
        service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, false);

        verify(accessGuard).stampModification(descriptors.get(AGENT));
        verify(store).modifyDescriptor(eq(AGENT), eq(1), any(), eq(ChangeKind.SHARING));
    }

    @Test
    @DisplayName("publishing cascades, so a published agent is actually usable")
    void publishCascades() {
        var result = service.setVisibility(AGENT, ResourceVisibility.published, true);

        assertEquals(ResourceVisibility.published.wireName(), descriptors.get(AGENT).getVisibility());
        assertEquals(ResourceVisibility.published.wireName(), descriptors.get(OWNED_CHILD).getVisibility());
        assertTrue(result.skippedIds().contains(BORROWED_CHILD));
    }

    @Test
    @DisplayName("ownership transfer is administrators only")
    void transferIsAdminOnly() {
        when(accessGuard.isAdmin()).thenReturn(false);
        assertThrows(ForbiddenException.class, () -> service.transferOwnership(AGENT, "dave", null, false));

        when(accessGuard.isAdmin()).thenReturn(true);
        service.transferOwnership(AGENT, "dave", null, false);
        assertEquals("dave", descriptors.get(AGENT).getOwnerId());
        assertEquals(Subjects.personalSpace("dave"), descriptors.get(AGENT).getSpaceId());
    }

    private static AccessLevel grantFor(DocumentDescriptor d, String subject) {
        if (d.getGrants() == null) {
            return null;
        }
        return d.getGrants().stream().filter(g -> subject.equals(g.getSubject())).map(ResourceGrant::accessLevel).findFirst().orElse(null);
    }

    @Test
    @DisplayName("a dry run reports the same lists as the real change and writes nothing")
    void dryRunWritesNothing() throws Exception {
        var preview = service.share(AGENT, Subjects.user("carol"), AccessLevel.VIEW, true, true);

        assertTrue(preview.dryRun());
        assertEquals(Set.of(AGENT, OWNED_CHILD), Set.copyOf(preview.updatedIds()));
        assertEquals(List.of(BORROWED_CHILD), preview.skippedIds(),
                "the preview must name what the share will leave alone, or the dialog shows a promise the share breaks");
        verify(store, never()).modifyDescriptor(any(), any(), any(), any());
    }

    @Test
    @DisplayName("every kind of change can be previewed without a write")
    void everyChangeHasADryRun() throws Exception {
        when(accessGuard.isAdmin()).thenReturn(true);
        when(accessGuard.callerSpaces()).thenReturn(CallerSpaces.of("alice", Set.of("/engineering")));

        service.revoke(AGENT, Subjects.user("carol"), true, true);
        service.setVisibility(AGENT, ResourceVisibility.published, true, true);
        service.moveToSpace(AGENT, Subjects.teamSpace("engineering"), true, true);
        service.transferOwnership(AGENT, "bob", null, true, true);

        verify(store, never()).modifyDescriptor(any(), any(), any(), any());
    }

    @Test
    @DisplayName("moving files the owner's resources under a team space they belong to, keeping ownership")
    void moveToOwnTeam() throws Exception {
        when(accessGuard.callerSpaces()).thenReturn(CallerSpaces.of("alice", Set.of("/engineering")));

        var result = service.moveToSpace(AGENT, Subjects.teamSpace("engineering"), true, false);

        assertEquals(Set.of(AGENT, OWNED_CHILD), Set.copyOf(result.updatedIds()));
        assertEquals(Subjects.teamSpace("engineering"), descriptors.get(AGENT).getSpaceId());
        assertEquals("alice", descriptors.get(AGENT).getOwnerId(), "moving is not a transfer: delete and re-share stay with the owner");
        assertEquals(Subjects.personalSpace("bob"), descriptors.get(BORROWED_CHILD).getSpaceId(),
                "a colleague's resource is never moved by somebody who only borrowed it");
    }

    @Test
    @DisplayName("moving into a space the caller is not in is refused")
    void moveIntoForeignSpaceRefused() throws Exception {
        when(accessGuard.callerSpaces()).thenReturn(CallerSpaces.of("alice", Set.of("/engineering")));

        assertThrows(ForbiddenException.class, () -> service.moveToSpace(AGENT, Subjects.teamSpace("finance"), true, false));
        verify(store, never()).modifyDescriptor(any(), any(), any(), any());
    }

    @Test
    @DisplayName("an administrator's move still needs a well-formed space id")
    void malformedSpaceRefusedEvenForAdmins() throws Exception {
        // Admins skip the membership check, so this is the only thing standing
        // between a typo'd prefix and a cascade filed under a space nobody holds.
        when(accessGuard.isAdmin()).thenReturn(true);

        for (String bad : List.of("group:engineering", "team:", "engineering", "team:/engineering/", "user:")) {
            assertThrows(IllegalArgumentException.class, () -> service.moveToSpace(AGENT, bad, true, false), bad);
        }
        verify(store, never()).modifyDescriptor(any(), any(), any(), any());

        assertTrue(ResourceSharingService.isCanonicalSpace(Subjects.teamSpace("engineering/backend")));
        assertTrue(ResourceSharingService.isCanonicalSpace(Subjects.personalSpace("alice@example.com")));
    }

    @Test
    @DisplayName("only the owner may move a resource")
    void onlyOwnerMoves() {
        when(accessGuard.callerSpaces()).thenReturn(CallerSpaces.of("alice", Set.of("/engineering")));

        assertThrows(ForbiddenException.class, () -> service.moveToSpace(BORROWED_CHILD, Subjects.teamSpace("engineering"), false, false));
    }

    // --- F1: sharing is a property of configuration. A conversation descriptor in
    // the same collection must not be shared, re-filed or re-owned — every one of
    // those writes it back without its owner. ---

    private static final String CONVERSATION = "conv00000000000000000";

    private void conversationStored() {
        DocumentDescriptor conversation = new DocumentDescriptor();
        conversation.setResource(URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + CONVERSATION + "?version=0"));
        descriptors.put(CONVERSATION, conversation);
    }

    @Test
    @DisplayName("F1: no sharing operation touches a conversation descriptor")
    void conversationsAreNotShareable() throws Exception {
        conversationStored();

        assertThrows(NotFoundException.class, () -> service.describe(CONVERSATION));
        assertThrows(NotFoundException.class, () -> service.share(CONVERSATION, "user:bob", AccessLevel.VIEW, false));
        assertThrows(NotFoundException.class, () -> service.revoke(CONVERSATION, "user:bob", false));
        assertThrows(NotFoundException.class, () -> service.setVisibility(CONVERSATION, ResourceVisibility.published, false));
        assertThrows(NotFoundException.class, () -> service.moveToSpace(CONVERSATION, "team:x", false, false));
        when(accessGuard.isAdmin()).thenReturn(true);
        assertThrows(NotFoundException.class, () -> service.transferOwnership(CONVERSATION, "mallory", null, false));

        verify(store, never()).modifyDescriptor(eq(CONVERSATION), any(), any(), any());
    }

    @Test
    @DisplayName("F1: a configuration resource is still shared")
    void configurationIsStillShareable() throws Exception {
        var result = service.share(AGENT, "user:bob", AccessLevel.VIEW, false);

        assertEquals(List.of(AGENT), result.updatedIds());
        verify(store).modifyDescriptor(eq(AGENT), eq(1), any(), eq(ChangeKind.SHARING));
    }
}
