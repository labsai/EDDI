/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces.directory;

import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.SpaceContext;
import ai.labs.eddi.engine.security.spaces.Subjects;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.json.JsonValue;
import jakarta.ws.rs.BadRequestException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The directory decides who a share reaches, so every rule here is one where
 * getting it wrong is silent: a grant stored for nobody, or for the wrong
 * person.
 */
class UserDirectoryTest {

    private static final CallerSpaces ALICE = CallerSpaces.of("alice", Set.of("/engineering"));

    private IUserDirectoryStore store;
    private SecurityIdentity identity;
    private SpaceContext spaceContext;
    private WorkspaceSettings settings;
    private ManagedExecutor executor;
    private UserDirectory directory;

    @BeforeEach
    void setUp() {
        store = mock(IUserDirectoryStore.class);
        identity = mock(SecurityIdentity.class);
        spaceContext = mock(SpaceContext.class);
        settings = mock(WorkspaceSettings.class);
        executor = mock(ManagedExecutor.class);
        when(settings.isStampingOwnership()).thenReturn(true);
        // Run scheduled writes inline, so a test can observe them.
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).execute(any());
        directory = new UserDirectory(store, identity, spaceContext, settings, executor, true, true);
    }

    private static DirectoryUser user(String principal, String username, String email, boolean verified, String name) {
        return new DirectoryUser(principal, "sub-" + principal, username, email, verified, name, List.of(), Instant.EPOCH, Instant.EPOCH);
    }

    private static DirectoryUser member(String principal, String email, String... groups) {
        List<String> teams = Arrays.stream(groups).map(Subjects::team).toList();
        return new DirectoryUser(principal, "sub-" + principal, principal, email, true, principal.toUpperCase(), teams, Instant.EPOCH,
                Instant.EPOCH);
    }

    @Nested
    @DisplayName("the directory cannot be harvested (M2)")
    class Harvest {

        @Test
        @DisplayName("a non-administrator is offered only people who share one of their teams, searched in the store")
        void nonAdminSearchesOwnTeamsOnly() {
            when(store.searchWithinTeams(eq("bob"), any(), any(), anyInt())).thenReturn(List.of(member("bob", "bob@example.com", "engineering")));

            var matches = directory.search("bob", 8, ALICE, false);

            assertEquals(1, matches.size());
            assertEquals(Subjects.user("bob"), matches.get(0).subject());
            assertEquals("bob@example.com", matches.get(0).detail(), "a teammate's email is fine to show");
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Collection<String>> teams = ArgumentCaptor.forClass(Collection.class);
            verify(store).searchWithinTeams(eq("bob"), teams.capture(), isNull(), anyInt());
            assertEquals(Set.of(Subjects.team("engineering")), Set.copyOf(teams.getValue()));
            verify(store, never()).search(anyString(), anyInt());
            verify(store, never()).searchTeams(anyString(), anyInt());
        }

        @Test
        @DisplayName("somebody outside the caller's teams is dropped even if the store returns them")
        void outsiderDropped() {
            when(store.searchWithinTeams(eq("mal"), any(), any(), anyInt())).thenReturn(List.of(member("mallory", "m@example.com", "finance")));

            assertTrue(directory.search("mal", 8, ALICE, false).isEmpty());
        }

        @Test
        @DisplayName("a caller in no team is offered nobody, and the store is not asked")
        void noTeamsNoPeople() {
            var loner = CallerSpaces.of("lone", Set.of());

            assertTrue(directory.search("bob", 8, loner, false).isEmpty());
            verify(store, never()).searchWithinTeams(anyString(), any(), any(), anyInt());
            verify(store, never()).search(anyString(), anyInt());
        }

        @Test
        @DisplayName("people are searched from three characters on, for administrators too")
        void shortQuerySearchesNobody() {
            assertTrue(directory.search("bo", 8, CallerSpaces.of("lone", Set.of()), true).isEmpty());
            assertTrue(directory.search("b", 8, ALICE, false).stream().noneMatch(m -> "user".equals(m.kind())));
            verify(store, never()).search(anyString(), anyInt());
            verify(store, never()).searchWithinTeams(anyString(), any(), any(), anyInt());
        }

        @Test
        @DisplayName("a short query still offers the caller's own teams, and only those, to a non-administrator")
        void ownTeamsOnShortQuery() {
            var matches = directory.search("en", 8, ALICE, false);

            assertEquals(List.of(Subjects.team("engineering")), matches.stream().map(UserDirectory.Match::subject).toList());
            verify(store, never()).searchTeams(anyString(), anyInt());
        }

        @Test
        @DisplayName("the email is shown to an administrator or a teammate, never to anybody else")
        void detailNeedsAdminOrSharedTeam() {
            var bob = member("bob", "bob@example.com", "finance");

            assertEquals("bob@example.com", directory.detailFor(bob, ALICE, true));
            assertEquals("bob@example.com", directory.detailFor(bob, CallerSpaces.of("carol", Set.of("/finance")), false));
            assertEquals("bob", directory.detailFor(bob, ALICE, false), "an outsider gets the username at most");
            assertEquals("bob", directory.detailFor(bob, null, false), "no caller, no team in common");
            assertNull(directory.detailFor(null, ALICE, true));
        }

        @Test
        @DisplayName("a username that is itself an email address is treated as one, as label and as detail")
        void emailShapedUsernameCountsAsEmail() {
            var bob = new DirectoryUser("u-bob", "sub-bob", "bob@example.com", "bob@example.com", true, null, List.of(Subjects.team("finance")),
                    Instant.EPOCH, Instant.EPOCH);

            assertEquals("u-bob", bob.label(), "no name: the principal, never the address, is the label");
            assertEquals("bob@example.com", directory.detailFor(bob, ALICE, true));
            assertEquals("bob@example.com", directory.detailFor(bob, CallerSpaces.of("carol", Set.of("/finance")), false));
            assertNull(directory.detailFor(bob, ALICE, false), "an outsider must not get the address as a username either");
            assertNull(directory.detailFor(bob, null, false));

            var private_ = new UserDirectory(store, identity, spaceContext, settings, executor, true, false);
            assertNull(private_.detailFor(bob), "expose-email=false withholds an email-shaped username too");
            assertEquals("bob", private_.detailFor(member("bob", "bob@example.com", "finance")), "a plain username is still shown");
        }

        @Test
        @DisplayName("unset, the directory follows workspace enforcement; set, the operator's word wins")
        void enabledFollowsEnforcement() {
            when(settings.isEnforcing()).thenReturn(false);
            assertFalse(new UserDirectory(store, identity, spaceContext, settings, executor, Optional.empty(), true, Optional.empty()).isActive(),
                    "no enforced workspaces, nothing to share, no directory");
            when(settings.isEnforcing()).thenReturn(true);
            assertTrue(new UserDirectory(store, identity, spaceContext, settings, executor, Optional.empty(), true, Optional.empty()).isActive());
            when(settings.isEnforcing()).thenReturn(false);
            assertTrue(new UserDirectory(store, identity, spaceContext, settings, executor, Optional.of(true), true, Optional.empty()).isActive());
        }
    }

    @Nested
    @DisplayName("search is not an email oracle")
    class SearchPrivacy {

        @Test
        @DisplayName("a match on an unverified email alone suggests nobody")
        void unverifiedEmailNotSearchable() {
            when(store.search(eq("ceo"), anyInt())).thenReturn(List.of(user("u-1", "jdoe", "ceo@example.com", false, "Jane Doe")));

            assertTrue(directory.search("ceo", 8, ALICE, true).isEmpty());
        }

        @Test
        @DisplayName("with emails hidden, a match on the email alone suggests nobody")
        void hiddenEmailNotSearchable() {
            var hidden = new UserDirectory(store, identity, spaceContext, settings, executor, true, false);
            when(store.search(eq("ceo"), anyInt())).thenReturn(List.of(user("u-1", "jdoe", "ceo@example.com", true, "Jane Doe")));

            assertTrue(hidden.search("ceo", 8, ALICE, true).isEmpty());
        }

        @Test
        @DisplayName("a name still finds the person, and a verified shown email does too")
        void nameAndVerifiedEmailSearchable() {
            when(store.search(eq("jan"), anyInt())).thenReturn(List.of(user("u-1", "jdoe", "ceo@example.com", false, "Jane Doe")));
            when(store.search(eq("ceo"), anyInt())).thenReturn(List.of(user("u-1", "jdoe", "ceo@example.com", true, "Jane Doe")));

            assertEquals(1, directory.search("jan", 8, ALICE, true).size());
            assertEquals(1, directory.search("ceo", 8, ALICE, true).size());
        }
    }

    @Nested
    @DisplayName("resolving a person")
    class ResolvePerson {

        @Test
        @DisplayName("an exact principal wins, even over a username that looks the same")
        void exactPrincipalFirst() {
            when(store.find("carol")).thenReturn(Optional.of(user("carol", "carol", null, false, "Carol")));

            assertEquals(Subjects.user("carol"), directory.resolveSubject("carol", ALICE, false));
            verify(store, never()).findByUsername(anyString());
        }

        @Test
        @DisplayName("a username resolves to that account's principal")
        void usernameResolves() {
            when(store.find("Carol.T")).thenReturn(Optional.empty());
            when(store.findByUsername("Carol.T")).thenReturn(List.of(user("f81d4fae", "carol.t", null, false, "Carol")));

            assertEquals(Subjects.user("f81d4fae"), directory.resolveSubject("user:Carol.T", ALICE, false));
        }

        @Test
        @DisplayName("a verified email resolves — the grant is stored against the principal, not the address")
        void verifiedEmailResolves() {
            when(store.find(anyString())).thenReturn(Optional.empty());
            when(store.findByVerifiedEmail("carol@example.com")).thenReturn(List.of(user("carol", "carol", "carol@example.com", true, "Carol")));

            assertEquals(Subjects.user("carol"), directory.resolveSubject("carol@example.com", ALICE, false),
                    "this is the share that used to be stored as user:carol@example.com and reach nobody");
        }

        @Test
        @DisplayName("an email the provider did not verify is not a way to find anybody")
        void unverifiedEmailRefused() {
            when(store.find(anyString())).thenReturn(Optional.empty());
            // The store only ever returns verified matches; an unverified address
            // therefore comes back empty, and the refusal must say why.
            when(store.findByVerifiedEmail(anyString())).thenReturn(List.of());

            var refusal = assertThrows(BadRequestException.class, () -> directory.resolveSubject("ceo@example.com", ALICE, false));
            assertTrue(refusal.getMessage().contains("verified"), refusal.getMessage());
        }

        @Test
        @DisplayName("somebody who never signed in is refused with a message that says so")
        void unknownPersonRefused() {
            when(store.find(anyString())).thenReturn(Optional.empty());

            var refusal = assertThrows(BadRequestException.class, () -> directory.resolveSubject("caorl", ALICE, false));
            assertTrue(refusal.getMessage().contains("signed in"), "'no such user' for a real colleague reads as a bug");
        }

        @Test
        @DisplayName("two accounts sharing a username are refused rather than guessed between")
        void ambiguousRefused() {
            when(store.find(anyString())).thenReturn(Optional.empty());
            when(store.findByUsername("sam")).thenReturn(List.of(user("sam-1", "sam", null, false, "Sam A"), user("sam-2", "Sam", null, false,
                    "Sam B")));

            var refusal = assertThrows(BadRequestException.class, () -> directory.resolveSubject("sam", ALICE, false));
            assertTrue(refusal.getMessage().contains("sam-1") && refusal.getMessage().contains("sam-2"));
        }

        @Test
        @DisplayName("an address that is one person's sign-in name and another's verified email is refused, naming both")
        void addressClaimedAsUsernameIsRefused() {
            when(store.find(anyString())).thenReturn(Optional.empty());
            when(store.findByUsername("carol@example.com"))
                    .thenReturn(List.of(user("9c1d", "carol@example.com", "someone@elsewhere.test", true, "Not Carol")));
            when(store.findByVerifiedEmail("carol@example.com")).thenReturn(List.of(user("carol", "carol", "carol@example.com", true, "Carol")));

            var refusal = assertThrows(BadRequestException.class, () -> directory.resolveSubject("carol@example.com", ALICE, false));
            assertTrue(refusal.getMessage().contains("user:9c1d") && refusal.getMessage().contains("user:carol"), refusal.getMessage());
            assertTrue(refusal.getMessage().contains("verified email"), refusal.getMessage());
        }

        @Test
        @DisplayName("an address two accounts hold as their verified email is refused without calling either a sign-in name")
        void addressVerifiedForTwoAccountsIsRefusedNeutrally() {
            when(store.find(anyString())).thenReturn(Optional.empty());
            when(store.findByUsername("team@example.com")).thenReturn(List.of());
            when(store.findByVerifiedEmail("team@example.com")).thenReturn(
                    List.of(user("a1", "anna", "team@example.com", true, "Anna"), user("b2", "ben", "team@example.com", true, "Ben")));

            var refusal = assertThrows(BadRequestException.class, () -> directory.resolveSubject("team@example.com", ALICE, false));

            assertTrue(refusal.getMessage().contains("user:a1") && refusal.getMessage().contains("user:b2"), refusal.getMessage());
            assertTrue(refusal.getMessage().contains("more than one account"), refusal.getMessage());
            assertFalse(refusal.getMessage().contains("sign-in name"), refusal.getMessage());
        }

        @Test
        @DisplayName("an address that is one person's principal and another's verified email is refused as well")
        void addressClaimedAsPrincipalIsRefused() {
            when(store.find("carol@example.com")).thenReturn(Optional.of(user("carol@example.com", "x", null, false, "Not Carol")));
            when(store.findByVerifiedEmail("carol@example.com")).thenReturn(List.of(user("carol", "carol", "carol@example.com", true, "Carol")));

            assertThrows(BadRequestException.class, () -> directory.resolveSubject("carol@example.com", ALICE, false));
        }

        @Test
        @DisplayName("the explicit user: form names exactly that principal, so the refusal's own advice works")
        void explicitFormNamesThePrincipal() {
            when(store.find("carol@example.com")).thenReturn(Optional.of(user("carol@example.com", "x", null, false, "Not Carol")));
            when(store.findByVerifiedEmail("carol@example.com")).thenReturn(List.of(user("carol", "carol", "carol@example.com", true, "Carol")));

            assertEquals(Subjects.user("carol@example.com"), directory.resolveSubject("user:carol@example.com", ALICE, false));
        }

        @Test
        @DisplayName("an address that is the same person's sign-in name and verified email resolves")
        void sameAccountOnBothPathsResolves() {
            DirectoryUser carol = user("f81d", "carol@example.com", "carol@example.com", true, "Carol");
            when(store.find(anyString())).thenReturn(Optional.empty());
            when(store.findByUsername("carol@example.com")).thenReturn(List.of(carol));
            when(store.findByVerifiedEmail("carol@example.com")).thenReturn(List.of(carol));

            assertEquals(Subjects.user("f81d"), directory.resolveSubject("carol@example.com", ALICE, false));
        }

        @Test
        @DisplayName("an unknown prefix is refused rather than read as a name")
        void unknownPrefixRefused() {
            assertThrows(BadRequestException.class, () -> directory.resolveSubject("group:engineering", ALICE, false));
            verify(store, never()).find(anyString());
        }

        @Test
        @DisplayName("with the directory switched off, a name passes through as it always did")
        void inactivePassesThrough() {
            var off = new UserDirectory(store, identity, spaceContext, settings, executor, false, true);

            assertEquals(Subjects.user("anyone@example.com"), off.resolveSubject("anyone@example.com", ALICE, false));
            verify(store, never()).find(anyString());
        }

        @Test
        @DisplayName("a new owner named in subject form is stored as the principal, not as \"user:bob\"")
        void principalFromSubjectForm() {
            // The Manager sent "user:bob" as the new owner for a whole release; an
            // owner id that is literally "user:bob" matches nobody's principal.
            when(store.find("bob")).thenReturn(Optional.of(user("bob", "bob", null, false, "Bob")));

            assertEquals("bob", directory.resolvePrincipal("user:bob"));
            assertEquals("bob", directory.resolvePrincipal(" bob "));
        }

        @Test
        @DisplayName("with the directory off, the subject prefix is still stripped from a new owner")
        void principalFromSubjectFormWhenInactive() {
            var off = new UserDirectory(store, identity, spaceContext, settings, executor, false, true);

            assertEquals("bob", off.resolvePrincipal("user:bob"));
        }
    }

    @Nested
    @DisplayName("resolving a team")
    class ResolveTeam {

        @Test
        @DisplayName("the caller's own team is valid before anybody else in it signed in")
        void ownTeamAccepted() {
            assertEquals(Subjects.team("engineering"), directory.resolveSubject("team:/engineering/", ALICE, false));
            verify(store, never()).teamExists(anyString());
        }

        @Test
        @DisplayName("a team some recorded user belongs to is valid")
        void knownTeamAccepted() {
            when(store.teamExists(Subjects.team("finance"))).thenReturn(true);

            assertEquals(Subjects.team("finance"), directory.resolveSubject("team:finance", ALICE, false));
        }

        @Test
        @DisplayName("a misspelt team is refused — it would be a grant nobody holds")
        void unknownTeamRefused() {
            when(store.teamExists(anyString())).thenReturn(false);

            assertThrows(BadRequestException.class, () -> directory.resolveSubject("team:markting", ALICE, false));
        }

        @Test
        @DisplayName("an administrator may name any team")
        void adminMayNameAnyTeam() {
            assertEquals(Subjects.team("markting"), directory.resolveSubject("team:markting", ALICE, true));
        }
    }

    @Nested
    @DisplayName("recording")
    class Recording {

        private void signedInAs(String principal, String email, Object verified) {
            var jwt = mock(JsonWebToken.class);
            when(jwt.getSubject()).thenReturn("sub-" + principal);
            when(jwt.getClaim("preferred_username")).thenReturn(principal);
            when(jwt.getClaim("email")).thenReturn(email);
            when(jwt.getClaim("email_verified")).thenReturn(verified);
            when(jwt.getClaim("name")).thenReturn("Name " + principal);
            when(identity.getPrincipal()).thenReturn(jwt);
            when(spaceContext.currentPrincipal()).thenReturn(principal);
            when(spaceContext.currentGroupPaths()).thenReturn(Set.of("/engineering"));
        }

        @Test
        @DisplayName("records what the token says, including teams and whether the email was verified")
        void recordsProfile() {
            signedInAs("alice", "alice@example.com", Boolean.TRUE);

            directory.recordCurrentCaller();

            var captor = ArgumentCaptor.forClass(DirectoryUser.class);
            verify(store).upsert(captor.capture());
            DirectoryUser recorded = captor.getValue();
            assertEquals("alice", recorded.principal());
            assertEquals("sub-alice", recorded.subject());
            assertEquals("alice@example.com", recorded.email());
            assertTrue(recorded.emailVerified());
            assertEquals(List.of(Subjects.team("engineering")), recorded.teams());
        }

        @Test
        @DisplayName("the write on the executor thread runs bound to the caller's org (plan §6.3)")
        void theAsyncWriteCarriesTheCallersOrg() throws Exception {
            signedInAs("alice", "alice@example.com", Boolean.TRUE);
            // a real other thread, so a missing hand-off would leave the write unbound
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                doAnswer(invocation -> pool.submit(invocation.<Runnable>getArgument(0)).get()).when(executor).execute(any());
                AtomicReference<Optional<OrgId>> boundOrg = new AtomicReference<>();
                doAnswer(invocation -> {
                    boundOrg.set(OrgContext.current());
                    return null;
                }).when(store).upsert(any());

                OrgContext.runAs(OrgId.DEFAULT, directory::recordCurrentCaller);

                assertEquals(Optional.of(OrgId.DEFAULT), boundOrg.get());
            } finally {
                pool.shutdownNow();
            }
        }

        @Test
        @DisplayName("email_verified arriving as a JSON value is still read, and 'false' stays false")
        void readsJsonBooleans() {
            signedInAs("alice", "\"alice@example.com\"", JsonValue.FALSE);

            directory.recordCurrentCaller();

            var captor = ArgumentCaptor.forClass(DirectoryUser.class);
            verify(store).upsert(captor.capture());
            assertFalse(captor.getValue().emailVerified());
            assertEquals("alice@example.com", captor.getValue().email(), "the JSON string's quotes must be stripped");
        }

        @Test
        @DisplayName("an unchanged caller is written once, not on every request")
        void writesOncePerChange() {
            signedInAs("alice", "alice@example.com", Boolean.TRUE);

            directory.recordCurrentCaller();
            directory.recordCurrentCaller();
            directory.recordCurrentCaller();

            verify(store, times(1)).upsert(any());
        }

        @Test
        @DisplayName("an anonymous caller is never recorded")
        void anonymousNotRecorded() {
            when(spaceContext.currentPrincipal()).thenReturn(null);

            directory.recordCurrentCaller();

            verify(store, never()).upsert(any());
        }

        @Test
        @DisplayName("nothing is recorded while authentication is off")
        void inactiveWithoutAuth() {
            when(settings.isStampingOwnership()).thenReturn(false);
            signedInAs("alice", "alice@example.com", Boolean.TRUE);

            directory.recordCurrentCaller();

            verify(store, never()).upsert(any());
        }

        @Test
        @DisplayName("a failed write is retried on the next request instead of being remembered as done")
        void failedWriteRetried() {
            signedInAs("alice", "alice@example.com", Boolean.TRUE);
            doAnswer(invocation -> {
                throw new IllegalStateException("database down");
            }).doNothing().when(store).upsert(any());

            directory.recordCurrentCaller();
            directory.recordCurrentCaller();

            verify(store, times(2)).upsert(any());
        }
    }

    @Nested
    @DisplayName("search and labels")
    class SearchAndLabels {

        @Test
        @DisplayName("offers teams first, never the caller themselves, and escapes nothing into a pattern")
        void searchOrdersAndExcludesSelf() {
            when(store.searchTeams("eve", 5)).thenReturn(List.of(Subjects.team("evening-shift")));
            when(store.search("eve", 6)).thenReturn(List.of(user("alice", "alice", "eve.alice@example.com", true, "Alice"),
                    user("eve", "eve", "eve@example.com", true, "Eve")));

            var matches = directory.search("eve", 5, ALICE, true);

            assertEquals("team", matches.get(0).kind());
            assertEquals("evening-shift", matches.get(0).label());
            assertTrue(matches.stream().noneMatch(m -> m.subject().equals(Subjects.user("alice"))), "sharing with yourself is never meant");
            assertTrue(matches.stream().anyMatch(m -> m.subject().equals(Subjects.user("eve")) && "eve@example.com".equals(m.detail())));
        }

        @Test
        @DisplayName("the email is withheld when the deployment does not expose it")
        void emailHiddenWhenNotExposed() {
            var private_ = new UserDirectory(store, identity, spaceContext, settings, executor, true, false);
            when(store.search(anyString(), anyInt())).thenReturn(List.of(user("eve", "eve", "eve@example.com", true, "Eve")));

            var matches = private_.search("eve", 5, ALICE, true);

            assertTrue(matches.stream().noneMatch(m -> "eve@example.com".equals(m.detail())));
        }

        @Test
        @DisplayName("labels are looked up once per page and then served from cache")
        void labelsAreCached() {
            when(store.findAll(any())).thenReturn(Map.of("bob", user("bob", "bob", null, false, "Bob Builder")));

            assertEquals("Bob Builder", directory.labelFor("bob"));
            assertEquals("Bob Builder", directory.labelFor("bob"));
            assertEquals("ghost", directory.labelFor("ghost"), "an unknown principal is shown as itself");
            assertNull(directory.labelFor(null));

            verify(store, times(2)).findAll(any());
        }

        @Test
        @DisplayName("an access check reads past the label cache, and an outage reaches it")
        void anAccessCheckReadsTheStore() {
            when(store.findAll(any())).thenReturn(Map.of("bob", user("bob", "bob", null, false, "Bob Builder")));
            when(store.find("bob")).thenReturn(Optional.empty()).thenThrow(new IllegalStateException("db down"));
            directory.lookup(List.of("bob"));

            assertTrue(directory.findForAccessCheck("bob").isEmpty(), "the cached label is not the answer");
            assertThrows(IllegalStateException.class, () -> directory.findForAccessCheck("bob"));
        }
    }

    /**
     * {@code eddi.workspaces.directory.stale-after} (#1087): somebody removed from
     * a team who never signs in again must stop being suggested, with their email,
     * to their former teammates — without disappearing from anything else.
     */
    @Nested
    @DisplayName("the stale-after window")
    class StaleAfter {

        private static final Instant NOW = Instant.parse("2026-11-18T12:00:00Z");
        private static final Duration WINDOW = Duration.ofDays(90);
        private static final Instant CUTOFF = NOW.minus(WINDOW);

        private UserDirectory windowed() {
            return windowed(WINDOW);
        }

        private UserDirectory windowed(Duration window) {
            return new UserDirectory(store, identity, spaceContext, settings, executor, true, true, window,
                    Clock.fixed(NOW, ZoneOffset.UTC));
        }

        private static DirectoryUser seenAt(String principal, Instant lastSeen) {
            return new DirectoryUser(principal, "sub-" + principal, principal, principal + "@example.com", true, principal.toUpperCase(),
                    List.of(Subjects.team("engineering")), Instant.EPOCH, lastSeen);
        }

        @Test
        @DisplayName("a teammate seen exactly at the cutoff still shares the team; a millisecond earlier, not")
        void sharesTeamAtTheBoundary() {
            var directory = windowed();

            assertTrue(directory.sharesTeam(seenAt("bob", CUTOFF), ALICE));
            assertTrue(directory.sharesTeam(seenAt("bob", NOW), ALICE));
            assertFalse(directory.sharesTeam(seenAt("bob", CUTOFF.minusMillis(1)), ALICE));
            assertFalse(directory.sharesTeam(seenAt("bob", null), ALICE), "an entry that cannot show it is current is not");
        }

        @Test
        @DisplayName("unset, nobody is ever stale — today's behaviour")
        void unsetNeverStale() {
            var directory = new UserDirectory(store, identity, spaceContext, settings, executor, true, true, null,
                    Clock.fixed(NOW, ZoneOffset.UTC));

            assertNull(directory.visibleSince());
            assertTrue(directory.sharesTeam(seenAt("bob", Instant.EPOCH), ALICE));
        }

        @Test
        @DisplayName("an access check without a token counts the teams of a sign-in within the window, and of any sign-in when none is set")
        void teamsForAccessCheck() {
            List<String> engineering = List.of(Subjects.team("engineering"));
            when(store.find("bob")).thenReturn(Optional.of(seenAt("bob", CUTOFF)), Optional.of(seenAt("bob", CUTOFF.minusMillis(1))),
                    Optional.of(seenAt("bob", null)), Optional.of(seenAt("bob", Instant.EPOCH)), Optional.empty());

            assertEquals(engineering, windowed().teamsForAccessCheck("bob"));
            assertEquals(List.of(), windowed().teamsForAccessCheck("bob"), "older than the window");
            assertEquals(List.of(), windowed().teamsForAccessCheck("bob"), "never recorded as seen");
            assertEquals(engineering, windowed(null).teamsForAccessCheck("bob"), "no window, no limit");
            assertEquals(List.of(), windowed().teamsForAccessCheck("bob"), "no entry");
        }

        @Test
        @DisplayName("a stale teammate's email is withheld from teammates, and still shown to an administrator")
        void detailHidesStaleEmail() {
            var directory = windowed();
            var fresh = seenAt("bob", CUTOFF);
            var stale = seenAt("bob", CUTOFF.minusMillis(1));

            assertEquals("bob@example.com", directory.detailFor(fresh, ALICE, false));
            assertEquals("bob", directory.detailFor(stale, ALICE, false), "the username, never the address");
            assertEquals("bob@example.com", directory.detailFor(stale, ALICE, true));
        }

        @Test
        @DisplayName("a non-administrator's search hands the cutoff to the store, and re-checks what comes back")
        void nonAdminSearchIsWindowed() {
            var directory = windowed();
            when(store.searchWithinTeams(eq("bob"), any(), any(), anyInt()))
                    .thenReturn(List.of(seenAt("bobby", CUTOFF), seenAt("bob-gone", CUTOFF.minusMillis(1))));

            var matches = directory.search("bob", 8, ALICE, false);

            verify(store).searchWithinTeams(eq("bob"), any(), eq(CUTOFF), anyInt());
            assertEquals(List.of(Subjects.user("bobby")), matches.stream().map(UserDirectory.Match::subject).toList(),
                    "a stale entry is dropped even when the store returns it");
        }

        @Test
        @DisplayName("an administrator's search still offers a stale person, with their email")
        void adminSeesStale() {
            var directory = windowed();
            when(store.search("bob", 9)).thenReturn(List.of(seenAt("bob", CUTOFF.minusSeconds(3600))));

            var matches = directory.search("bob", 8, ALICE, true);

            assertEquals(1, matches.size());
            assertEquals("bob@example.com", matches.get(0).detail());
            verify(store, never()).searchWithinTeams(anyString(), any(), any(), anyInt());
        }

        @Test
        @DisplayName("hidden is not gone: a stale person still resolves by principal, username and verified email, and still labels their grants")
        void staleStillResolvesAndLabels() {
            var directory = windowed();
            var stale = new DirectoryUser("bob", "sub-bob", "bob.smith", "bob.smith@example.com", true, "BOB",
                    List.of(Subjects.team("engineering")), Instant.EPOCH, CUTOFF.minusSeconds(3600));
            when(store.find("bob")).thenReturn(Optional.of(stale));
            when(store.findByUsername("bob.smith")).thenReturn(List.of(stale));
            when(store.findByVerifiedEmail("bob.smith@example.com")).thenReturn(List.of(stale));
            when(store.findAll(any())).thenReturn(Map.of("bob", stale));

            assertEquals(Subjects.user("bob"), directory.resolveSubject("bob", ALICE, false));
            assertEquals(Subjects.user("bob"), directory.resolveSubject("bob.smith", ALICE, false), "by username");
            assertEquals(Subjects.user("bob"), directory.resolveSubject("bob.smith@example.com", ALICE, false), "by verified email");
            assertEquals("BOB", directory.labelFor("bob"));
        }

        @Test
        @DisplayName("a non-positive window means never; one under an hour is raised to an hour")
        void windowIsValidated() {
            assertNull(windowed(Duration.ZERO).visibleSince());
            assertNull(windowed(Duration.ofDays(-1)).visibleSince());
            assertEquals(NOW.minus(Duration.ofHours(1)), windowed(Duration.ofMinutes(5)).visibleSince());
            assertEquals(NOW.minus(Duration.ofHours(1)), windowed(Duration.ofHours(1)).visibleSince());
            assertEquals(NOW.minus(UserDirectory.MAX_STALE_AFTER), windowed(Duration.ofSeconds(40_000_000_000_000_000L)).visibleSince(),
                    "a window past what the stores (or Instant) can hold is lowered to a century, not a failed search");
        }

        @Test
        @DisplayName("an administrator's search computes no cutoff at all")
        void adminSearchNeedsNoCutoff() {
            Clock broken = new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    throw new IllegalStateException("no cutoff should be needed");
                }
            };
            var directory = new UserDirectory(store, identity, spaceContext, settings, executor, true, true, WINDOW, broken);
            when(store.search("bob", 9)).thenReturn(List.of(seenAt("bob", CUTOFF.minusSeconds(3600))));

            assertEquals("bob@example.com", directory.search("bob", 8, ALICE, true).get(0).detail());
        }

        @Test
        @DisplayName("a suggestion's detail uses the search's cutoff, not one taken a moment later")
        void detailUsesTheSearchCutoff() {
            Clock ticking = new Clock() {
                private Instant next = NOW;

                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    Instant now = next;
                    next = next.plusMillis(1);
                    return now;
                }
            };
            var directory = new UserDirectory(store, identity, spaceContext, settings, executor, true, true, WINDOW, ticking);
            when(store.searchWithinTeams(eq("bob"), any(), any(), anyInt())).thenReturn(List.of(seenAt("bobby", CUTOFF)));

            var matches = directory.search("bob", 8, ALICE, false);

            assertEquals("bobby@example.com", matches.get(0).detail(), "suggested as a teammate, so shown as one");
        }

        @Test
        @DisplayName("the cutoff is truncated to milliseconds, the precision MongoDB keeps")
        void cutoffIsMillis() {
            var directory = new UserDirectory(store, identity, spaceContext, settings, executor, true, true, WINDOW,
                    Clock.fixed(NOW.plusNanos(1_500_000), ZoneOffset.UTC));

            assertEquals(CUTOFF.plusMillis(1), directory.visibleSince());
        }
    }
}
