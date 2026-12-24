/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@DisplayName("TeamGrantPruner — a leaver's conversations lose the team's documents")
class TeamGrantPrunerTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8e0";
    private static final TeamSpace ENG = TeamSpace.parse("engineering").orElseThrow();

    private final IAttachmentStore store = mock(IAttachmentStore.class);
    private IAttachmentStore used = store;
    private final CallerIdentityContext identities = mock(CallerIdentityContext.class);
    private boolean enabled = true;
    private boolean approver;
    private CallerIdentity bound;
    private TeamGrantPruner pruner;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        Instance<IAttachmentStore> stores = mock(Instance.class);
        when(stores.isResolvable()).thenReturn(true);
        when(stores.get()).thenAnswer(call -> used);
        Instance<CallerIdentityContext> contexts = mock(Instance.class);
        when(contexts.isResolvable()).thenReturn(true);
        when(contexts.get()).thenReturn(identities);
        pruner = new TeamGrantPruner(stores, contexts, new TeamLibraryEnvironment() {
            @Override
            public boolean enabled() {
                return enabled;
            }

            @Override
            public boolean approverBound() {
                return approver;
            }

            @Override
            public CallerIdentity identity() {
                return bound;
            }
        });
    }

    private static CallerIdentity identity(String token, String userId, String... teams) {
        return new CallerIdentity(token, userId, null, Map.of(), false, List.of(teams));
    }

    @Test
    @DisplayName("the user's own turn keeps the grants of the token's teams only")
    void ownTurn() {
        bound = identity("jwt", "carol", "team:engineering");
        pruner.beforeTurn(CONV, "carol");
        verify(store).revokeTeamGrants(CONV, Set.of(ENG.ownerKey()));

        bound = identity("jwt", "carol");
        pruner.beforeTurn(CONV, "carol");
        verify(store).revokeTeamGrants(CONV, Set.of());
    }

    @Test
    @DisplayName("a download asks the request's token")
    void download() {
        when(identities.capture()).thenReturn(identity("jwt", "carol"));
        pruner.beforeDownload(CONV, "carol");
        verify(store).revokeTeamGrants(CONV, Set.of());
    }

    @Test
    @DisplayName("nobody else's identity, no token, an approver or the feature off: nothing is withdrawn")
    void saysNothing() {
        pruner.beforeTurn(CONV, "carol");
        bound = identity("jwt", "admin");
        pruner.beforeTurn(CONV, "carol");
        bound = identity(null, "carol");
        pruner.beforeTurn(CONV, "carol");
        bound = identity("jwt", "carol");
        approver = true;
        pruner.beforeTurn(CONV, "carol");
        approver = false;
        enabled = false;
        pruner.beforeTurn(CONV, "carol");
        pruner.beforeDownload(CONV, "carol");
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("a store that fails: the caller is told that nothing may be read, without an exception")
    void failure() {
        bound = identity("jwt", "carol");
        when(store.revokeTeamGrants(any(), any())).thenThrow(new IllegalStateException("down"));
        assertDoesNotThrow(() -> assertFalse(pruner.beforeTurn(CONV, "carol"), "nothing may be read now"));
        verify(store).revokeTeamGrants(CONV, Set.of());
        verifyNoMoreInteractions(store);
        when(identities.capture()).thenReturn(bound);
        assertFalse(pruner.beforeDownload(CONV, "carol"));
    }

    @Test
    @DisplayName("a token that was withheld still says the user is in no team; an identity that never had one says nothing")
    void withheldCredentials() {
        bound = identity(null, "carol").withoutCredentials();
        pruner.beforeTurn(CONV, "carol");
        verifyNoInteractions(store);

        bound = identity("jwt", "carol").withoutCredentials().withoutCredentials();
        pruner.beforeTurn(CONV, "carol");
        verify(store).revokeTeamGrants(CONV, Set.of());
    }

    @Test
    @DisplayName("against a store that holds grants: a token withheld on the turn takes the kept grant away, the token of a member does not")
    void withheldCredentialsRemoveAHeldGrant() throws Exception {
        String ref = "team-doc";
        var held = new InMemoryAttachmentStore().put(ref, "handbook.pdf", "application/pdf", 10, "origin");
        held.promote(ref, "origin", new OwnerRef(OwnerScope.TEAM, ENG.ownerKey(), "bob"), new LibraryMeta("Handbook", "handbook", null, null));
        held.grantAccess(ref, CONV);
        used = held;

        bound = identity("jwt", "carol", "team:engineering");
        assertTrue(pruner.beforeTurn(CONV, "carol"));
        assertTrue(held.isGranted(ref, CONV), "still a member");

        bound = identity("jwt", "carol").withoutCredentials();
        assertTrue(pruner.beforeTurn(CONV, "carol"));
        assertFalse(held.isGranted(ref, CONV), "the grant is gone");
        assertTrue(held.isGranted(ref, "origin"), "another conversation keeps its own");
    }
}
