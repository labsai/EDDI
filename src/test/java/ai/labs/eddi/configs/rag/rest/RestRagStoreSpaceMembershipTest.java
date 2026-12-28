/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.audit.rest.AdminActionRecorder;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.PinnedDestination;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.OwedAt;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.StillByHand;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantChecker;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A knowledge base's vector store is opened by the server later, with no caller
 * to ask. So saving one needs membership of every space whose secrets it names,
 * and a stored one is never opened for a request whose caller lacks it: the
 * deletion still completes and says what it left where.
 */
@DisplayName("RestRagStore — knowledge bases that name another space's secrets")
class RestRagStoreSpaceMembershipTest {

    private static final String KB = "aabbccddee1122334455667788";
    private static final String OWN_SPACE = "team:research";
    private static final String FOREIGN_TENANT = SpaceTenants.tenantFor("team:finance");

    private final IRagStore ragStore = mock(IRagStore.class);
    private final RagSourceIngestionService sources = mock(RagSourceIngestionService.class);
    private final EmbeddingStoreFactory stores = mock(EmbeddingStoreFactory.class);
    private final VaultGrantChecker checker = mock(VaultGrantChecker.class);
    private final ResourceAccessGuard accessGuard = mock(ResourceAccessGuard.class);
    private final WorkspaceSettings settings = mock(WorkspaceSettings.class);
    private final AdminActionRecorder adminActions = mock(AdminActionRecorder.class);
    private static final PinnedDestination PINNED = new PinnedDestination("digest", Map.of("host", "db.example"));
    private RestRagStore rest;

    @BeforeEach
    void setUp() throws Exception {
        when(accessGuard.settings()).thenReturn(settings);
        when(settings.isEnforcing()).thenReturn(true);
        when(accessGuard.callerSpaces()).thenReturn(new CallerSpaces(Set.of("alice"), Set.of(OWN_SPACE), Set.of()));
        rest = new RestRagStore(ragStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class), accessGuard, sources, stores);
        rest.useSpaceReferenceGuard(new SpaceReferenceGuard(checker, accessGuard));
        rest.useAdminActions(adminActions);
        IResourceStore.IResourceId created = mock(IResourceStore.IResourceId.class);
        when(created.getId()).thenReturn(KB);
        when(created.getVersion()).thenReturn(1);
        when(ragStore.create(any())).thenReturn(created);
        when(ragStore.update(anyString(), anyInt(), any())).thenReturn(2);
        when(sources.pinStore(any(), any())).thenReturn(PINNED);
    }

    private void names(String... tenants) {
        when(checker.referencedTenantsOf(any())).thenReturn(Set.of(tenants));
    }

    private static RagConfiguration pgVector(String password) {
        var config = new RagConfiguration();
        config.setName("docs");
        config.setStoreNamespace("id");
        config.setStoreType("pgvector");
        config.setStoreParameters(Map.of("host", "db.example", "password", password, "dimension", "8"));
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("model", "m", "apiKey", "${vault:embedding-key}"));
        return config;
    }

    private static RagConfiguration personal(RagConfiguration config) {
        config.setAudience(KnowledgeBaseAudience.OWNER);
        config.setOwner("alice");
        return config;
    }

    private static IngestionSource crawl() {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("site");
        source.setWeb(web);
        return source;
    }

    private void gone() throws Exception {
        when(ragStore.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
    }

    @SuppressWarnings("unchecked")
    private static List<String> warnings(Response response) {
        Object entity = response.getEntity();
        return entity == null ? List.of() : (List<String>) ((Map<String, Object>) entity).get("warnings");
    }

    @Nested
    @DisplayName("saving")
    class Saving {

        @Test
        @DisplayName("a create that names a space the caller is not a member of is refused, and nothing is stored")
        void createNeedsMembership() throws Exception {
            names(FOREIGN_TENANT);

            var refused = assertThrows(ForbiddenException.class, () -> rest.createRag(pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}")));

            assertTrue(refused.getMessage().contains(FOREIGN_TENANT), refused.getMessage());
            verify(ragStore, never()).create(any());
        }

        @Test
        @DisplayName("an update and a copy are held to the same rule")
        void updateAndDuplicateNeedMembership() throws Exception {
            names(FOREIGN_TENANT);
            when(ragStore.read(KB, 1)).thenReturn(pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}"));

            assertThrows(ForbiddenException.class, () -> rest.updateRag(KB, 1, pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}")));
            assertThrows(ForbiddenException.class, () -> rest.duplicateRag(KB, 1));

            verify(ragStore, never()).update(anyString(), anyInt(), any());
            verify(ragStore, never()).create(any());
        }

        @Test
        @DisplayName("a member, an administrator and a deployment without workspace enforcement save as before")
        void membersAndAdministratorsSave() throws Exception {
            names(SpaceTenants.tenantFor(OWN_SPACE), "default");
            assertEquals(201, rest.createRag(pgVector("${vault:" + SpaceTenants.tenantFor(OWN_SPACE) + "/db-pass}")).getStatus());

            names(FOREIGN_TENANT);
            when(accessGuard.isAdmin()).thenReturn(true);
            assertEquals(201, rest.createRag(pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}")).getStatus());

            when(accessGuard.isAdmin()).thenReturn(false);
            when(settings.isEnforcing()).thenReturn(false);
            assertEquals(201, rest.createRag(pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}")).getStatus());
        }

        @Test
        @DisplayName("an update that removes a source of a stored knowledge base the caller may not open is refused before anything is recorded")
        void removingASourceNeedsMembershipOfTheStoredVersion() throws Exception {
            RagConfiguration stored = pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}");
            stored.setSources(new ArrayList<>(List.of(crawl())));
            when(ragStore.read(KB, 1)).thenReturn(stored);
            RagConfiguration incoming = pgVector("${vault:db-pass}");
            when(checker.referencedTenantsOf(incoming)).thenReturn(Set.of("default"));
            when(checker.referencedTenantsOf(stored)).thenReturn(Set.of(FOREIGN_TENANT));
            when(sources.removesSourceContent(any(), any())).thenReturn(true);

            var refused = assertThrows(ForbiddenException.class, () -> rest.updateRag(KB, 1, incoming));

            assertTrue(refused.getMessage().contains("administrator"), refused.getMessage());
            verify(sources, never()).announceRemovals(any(), any(), any(), any(), any());
            verify(sources, never()).discardRemovedSources(any(), any(), any(), anyList(), any());
            verify(ragStore, never()).update(anyString(), anyInt(), any());
        }

        @Test
        @DisplayName("removing a source is judged by the expanded store parameters, and the whole removal uses the ones judged")
        void aRemovedSourceIsJudgedAndRemovedWithOneExpansion() throws Exception {
            RagConfiguration stored = pgVector("${vars:db-pass}");
            stored.setSources(new ArrayList<>(List.of(crawl())));
            when(ragStore.read(KB, 1)).thenReturn(stored);
            RagConfiguration incoming = pgVector("${vars:db-pass}");
            when(sources.removesSourceContent(any(), any())).thenReturn(true);
            names("default");
            when(checker.referencedTenantsOf(PINNED.binding())).thenReturn(Set.of(FOREIGN_TENANT));

            assertThrows(ForbiddenException.class, () -> rest.updateRag(KB, 1, incoming));
            verify(ragStore, never()).update(anyString(), anyInt(), any());

            when(checker.referencedTenantsOf(PINNED.binding())).thenReturn(Set.of("default"));
            clearInvocations(sources);

            assertEquals(200, rest.updateRag(KB, 1, incoming).getStatus());

            verify(sources, times(1)).pinStore(KB, stored);
            verify(sources).requireRemovalAuthorized(stored, incoming, PINNED);
            verify(sources).announceRemovals(KB, 1, stored, incoming, PINNED);
            verify(sources).discardRemovedSources(eq(KB), eq(stored), eq(incoming), anyList(), eq(PINNED));
        }

        @Test
        @DisplayName("an update that removes a source is not stored while the store parameters cannot be expanded")
        void aRemovedSourceNeedsAStoreThatCanBeDetermined() throws Exception {
            RagConfiguration stored = pgVector("${vars:db-pass}");
            stored.setSources(new ArrayList<>(List.of(crawl())));
            when(ragStore.read(KB, 1)).thenReturn(stored);
            when(sources.removesSourceContent(any(), any())).thenReturn(true);
            names("default");
            when(sources.pinStore(any(), any())).thenThrow(new IllegalStateException("db-pass is not defined"));

            assertThrows(ServiceUnavailableException.class, () -> rest.updateRag(KB, 1, pgVector("${vars:db-pass}")));

            verify(ragStore, never()).update(anyString(), anyInt(), any());
        }
    }

    @Nested
    @DisplayName("deleting a stored one")
    class Deleting {

        @Test
        @DisplayName("a caller who is no member deletes it, nothing is opened, and the answer says where the vectors are")
        void nonMemberDeleteOpensNothing() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}"));
            stored.setSources(new ArrayList<>(List.of(crawl())));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            names(FOREIGN_TENANT);
            gone();

            Response response = rest.deleteRag(KB, 1, false, false);

            assertEquals(200, response.getStatus());
            verify(sources).eraseContentWithoutStore(KB, stored);
            verify(sources, never()).removeSchedules(any(), any(), any());
            verify(stores, never()).removeKnowledgeBaseVectors(any(), any());
            List<String> warnings = warnings(response);
            assertEquals(1, warnings.size());
            assertTrue(warnings.get(0).contains("pgvector") && warnings.get(0).contains("not a member")
                    && warnings.get(0).contains("administrator"), warnings.get(0));
            assertEquals("VECTORS_LEFT_BEHIND", ((Map<?, ?>) response.getEntity()).get("code"));
            verify(adminActions).recordLeftBehind(eq("ragstore/rags"), anyList(), anyString());
        }

        @Test
        @DisplayName("a permanent delete by a caller who is no member completes without the store, and removes what EDDI itself holds")
        void nonMemberPermanentDeleteCompletes() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}"));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names(FOREIGN_TENANT);
            gone();

            Response response = rest.deleteRag(KB, 1, true, true);

            verify(sources, atLeastOnce()).eraseContentWithoutStore(KB, stored);
            verify(sources, never()).eraseContent(any(), any(), any());
            verify(stores, never()).removeKnowledgeBaseVectors(any(), any());
            verify(ragStore).deleteAllPermanently(KB);
            assertEquals(1, warnings(response).size(), "said once, not once per stage");
            assertTrue(warnings(response).get(0).contains("repeat this delete") && warnings(response).get(0).contains("permanent=true"),
                    warnings(response).get(0));
            var order = inOrder(sources, ragStore);
            order.verify(sources).linkOwedRemovalsTo(KB, "alice");
            order.verify(sources).oweRemovalByHand(KB, stored, PINNED);
            order.verify(ragStore).deleteAllPermanently(KB);
        }

        @Test
        @DisplayName("what is left must be on record before a permanent delete goes on")
        void unrecordedVectorsKeepTheConfiguration() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}"));
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names(FOREIGN_TENANT);
            gone();
            doThrow(new IllegalStateException("database down")).when(sources).oweRemovalByHand(KB, stored, PINNED);

            assertThrows(ServiceUnavailableException.class, () -> rest.deleteRag(KB, 1, true, true));

            verify(ragStore, never()).deleteAllPermanently(any());
        }

        @Test
        @DisplayName("when the store cannot be determined, a permanent delete stops before the files go")
        void undeterminedStoreKeepsTheFiles() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}"));
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names(FOREIGN_TENANT);
            gone();
            when(sources.pinStore(KB, stored)).thenThrow(new IllegalStateException("not defined"));

            assertThrows(ServiceUnavailableException.class, () -> rest.deleteRag(KB, 1, true, true));

            verify(sources, never()).eraseContentWithoutStore(any(), any());
            verify(ragStore, never()).deleteAllPermanently(any());
        }

        @Test
        @DisplayName("repeating the permanent delete settles what an earlier one had to leave, for a caller who may open the store")
        void repeatedPermanentDeleteSettles() throws Exception {
            RagConfiguration left = pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}");
            names(FOREIGN_TENANT);
            gone();
            when(sources.settleOwedByHand(eq(KB), any())).thenAnswer(inv -> {
                Predicate<RagConfiguration> mayOpen = inv.getArgument(1);
                return mayOpen.test(left) ? List.of() : List.of(new StillByHand(left, false, false));
            });

            List<String> warnings = warnings(rest.deleteRag(KB, 1, true, false));
            assertEquals(1, warnings.size(), "still no member");
            String said = warnings.get(0);
            assertTrue(said.contains("administrator") && said.contains("permanent=true"), said);
            // The store is on a record this caller cannot read.
            assertFalse(said.contains("pgvector") || said.contains("table") || said.contains("metadata"), said);
            verify(adminActions).recordLeftBehind(eq("ragstore/rags"), argThat(path -> path.contains("pgvector")), anyString());

            when(accessGuard.isAdmin()).thenReturn(true);
            Response byAdministrator = rest.deleteRag(KB, 1, true, false);

            assertEquals(200, byAdministrator.getStatus());
            assertEquals(List.of(), warnings(byAdministrator));
        }

        @Test
        @DisplayName("a permanent delete the vault grant refuses completes, and the answer says the removal is on record")
        void refusedGrantDoesNotBlockAPermanentDelete() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:agent-only}"));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names("default");
            gone();
            when(sources.eraseContent(KB, stored, PINNED)).thenReturn(Set.of(OwedAt.ITS_STORE));

            Response response = rest.deleteRag(KB, 1, true, true);

            var order = inOrder(sources, ragStore);
            order.verify(sources).linkOwedRemovalsTo(KB, stored.getOwner());
            order.verify(ragStore).deleteAllPermanently(KB);
            List<String> warnings = warnings(response);
            assertEquals(1, warnings.size());
            assertTrue(warnings.get(0).contains("allowedAgents") && warnings.get(0).contains("by itself"), warnings.get(0));
            verifyNoInteractions(adminActions);
        }

        @ParameterizedTest(name = "permanent: {0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("content left in a store the knowledge base used earlier is reported without naming the store of the deleted version")
        void contentInAnEarlierStoreIsNotPlacedInTheCurrentOne(boolean permanent) throws Exception {
            RagConfiguration stored = pgVector("${vault:open}");
            if (permanent) {
                personal(stored);
            }
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names("default");
            gone();
            when(sources.eraseContent(KB, stored, PINNED)).thenReturn(Set.of(OwedAt.ANOTHER_STORE));
            when(sources.removeSchedules(KB, stored, PINNED)).thenReturn(Set.of(OwedAt.ANOTHER_STORE));

            List<String> elsewhere = warnings(rest.deleteRag(KB, 1, permanent, true));

            assertEquals(1, elsewhere.size(), elsewhere.toString());
            assertTrue(elsewhere.get(0).contains("used before") && elsewhere.get(0).contains("allowedAgents"), elsewhere.get(0));
            assertFalse(elsewhere.get(0).contains("pgvector") || elsewhere.get(0).contains(KB), elsewhere.get(0));

            when(sources.eraseContent(KB, stored, PINNED)).thenReturn(Set.of(OwedAt.ITS_STORE, OwedAt.ANOTHER_STORE));
            when(sources.removeSchedules(KB, stored, PINNED)).thenReturn(Set.of(OwedAt.ITS_STORE, OwedAt.ANOTHER_STORE));

            List<String> both = warnings(rest.deleteRag(KB, 1, permanent, true));

            assertEquals(2, both.size(), both.toString());
            both.forEach(warning -> assertTrue(warning.contains("Narrow the grant again"), warning));
            assertTrue(both.get(0).contains("pgvector"), both.get(0));
            assertEquals(elsewhere.get(0), both.get(1));
        }

        @Test
        @DisplayName("a store that is merely unreachable still fails a permanent delete, to be repeated")
        void unreachableStoreStillFails() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:db-pass}"));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names("default");
            gone();
            when(sources.eraseContent(KB, stored, PINNED)).thenThrow(new IllegalStateException("down"));

            assertThrows(ServiceUnavailableException.class, () -> rest.deleteRag(KB, 1, true, true));

            verify(ragStore, never()).deleteAllPermanently(any());
        }

        @Test
        @DisplayName("an ordinary delete whose removal the vault grant refuses says so instead of only logging it")
        void refusedGrantOnAnOrdinaryDeleteIsReported() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:agent-only}"));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            names("default");
            gone();
            doThrow(new SecretResolver.SecretNotGrantedException("refused")).when(stores).removeKnowledgeBaseVectors(KB, stored, PINNED.binding());

            Response response = rest.deleteRag(KB, 1, false, false);

            assertEquals(200, response.getStatus());
            assertTrue(warnings(response).get(0).contains("permanent=true"), warnings(response).get(0));
        }

        @Test
        @DisplayName("a grant that could not be checked is said once, without the advice to open it, for either delete")
        void uncheckedGrantIsNotAnsweredAsARefusal() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:agent-only}"));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names("default");
            gone();
            doThrow(new SecretResolver.SecretChangingException("unread")).when(stores).removeKnowledgeBaseVectors(KB, stored, PINNED.binding());
            when(sources.eraseContent(KB, stored, PINNED)).thenReturn(Set.of(OwedAt.UNKNOWN));
            when(sources.removeSchedules(KB, stored, PINNED)).thenReturn(Set.of(), Set.of(OwedAt.UNKNOWN));

            for (boolean permanent : List.of(false, true)) {
                List<String> warnings = warnings(rest.deleteRag(KB, 1, permanent, true));
                assertEquals(1, warnings.size(), warnings.toString());
                assertTrue(warnings.get(0).contains("access list") && warnings.get(0).contains("retried"), warnings.get(0));
                assertFalse(warnings.get(0).contains("allowedAgents"), warnings.get(0));
            }
        }

        @Test
        @DisplayName("a deletion that cannot tell whether vectors are left says so")
        void whatCannotBeToldIsSaid() throws Exception {
            RagConfiguration stored = pgVector("${vault:db-pass}");
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            names("default");
            gone();
            when(sources.removeSchedules(KB, stored, PINNED)).thenReturn(Set.of(OwedAt.UNKNOWN))
                    .thenThrow(new IllegalStateException("database down"));

            for (String how : List.of("records unreadable", "removal failed")) {
                List<String> warnings = warnings(rest.deleteRag(KB, 1, false, false));
                assertEquals(1, warnings.size(), how);
                assertTrue(warnings.get(0).contains("could not be checked") && warnings.get(0).contains("server log")
                        && warnings.get(0).contains("retried"), warnings.get(0));
                assertFalse(warnings.get(0).contains("permanent=true"), "nothing of it is EDDI's to remove by repeating");
            }
        }

        @Test
        @DisplayName("documents ingested directly whose removal failed are on no record, so the answer says how to have them removed")
        void failedRemovalOfDirectDocumentsIsSaid() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:db-pass}"));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            names("default");
            gone();
            doThrow(new IllegalStateException("down")).when(stores).removeKnowledgeBaseVectors(KB, stored, PINNED.binding());

            List<String> warnings = warnings(rest.deleteRag(KB, 1, false, false));

            assertEquals(1, warnings.size());
            assertTrue(warnings.get(0).contains("could not be checked") && warnings.get(0).contains("permanent=true"), warnings.get(0));
        }

        @Test
        @DisplayName("what could not be checked is said beside what waits for the grant, once")
        void notCheckedIsSaidBesideTheGrant() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:agent-only}"));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names("default");
            gone();
            when(sources.eraseContent(KB, stored, PINNED)).thenReturn(Set.of(OwedAt.ITS_STORE));
            when(sources.removeSchedules(KB, stored, PINNED)).thenReturn(Set.of(OwedAt.ITS_STORE, OwedAt.UNKNOWN));

            List<String> warnings = warnings(rest.deleteRag(KB, 1, true, true));

            assertEquals(2, warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains("allowedAgents"), warnings.get(0));
            assertTrue(warnings.get(1).contains("could not be checked"), warnings.get(1));
        }

        @Test
        @DisplayName("what waits for a caller at another store is settled or said although the removal here waits for the grant")
        void owedByHandIsSaidBesideTheGrant() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:agent-only}"));
            RagConfiguration elsewhere = pgVector("${vault:agent-only}");
            elsewhere.setStoreType("qdrant");
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names("default");
            gone();
            when(sources.eraseContent(KB, stored, PINNED)).thenReturn(Set.of(OwedAt.ITS_STORE));
            when(sources.settleOwedByHand(eq(KB), any())).thenReturn(List.of(new StillByHand(elsewhere, true, false),
                    new StillByHand(stored, true, true)));

            List<String> warnings = warnings(rest.deleteRag(KB, 1, true, true));

            assertEquals(2, warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains("pgvector") && warnings.get(0).contains("by itself"), warnings.get(0));
            assertTrue(warnings.get(1).contains("qdrant") && warnings.get(1).contains("repeat this delete"), warnings.get(1));
            var order = inOrder(sources);
            order.verify(sources).linkOwedRemovalsTo(KB, "alice");
            order.verify(sources).settleOwedByHand(eq(KB), any());

            when(sources.settleOwedByHand(eq(KB), any())).thenThrow(new IllegalStateException("down"));
            assertThrows(ServiceUnavailableException.class, () -> rest.deleteRag(KB, 1, true, true));
        }

        @Test
        @DisplayName("what waits for the grant is said although the newest version's store may not be opened")
        void grantIsSaidBesideTheMissingMembership() throws Exception {
            RagConfiguration newest = personal(pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}"));
            RagConfiguration named = personal(pgVector("${vault:agent-only}"));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(named);
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(newest);
            names("default");
            when(checker.referencedTenantsOf(newest)).thenReturn(Set.of(FOREIGN_TENANT));
            gone();
            when(sources.removeSchedules(KB, named, PINNED)).thenReturn(Set.of(OwedAt.ITS_STORE, OwedAt.ANOTHER_STORE));

            List<String> warnings = warnings(rest.deleteRag(KB, 1, true, true));

            assertEquals(3, warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains("not a member"), warnings.get(0));
            assertTrue(warnings.get(1).contains("allowedAgents") && !warnings.get(1).contains("permanent=true"), warnings.get(1));
            assertTrue(warnings.get(2).contains("used before"), warnings.get(2));
        }

        @Test
        @DisplayName("a delete that was made is not answered as failed when the versions left cannot be read; nothing is removed then")
        void unreadableVersionsAfterTheDelete() throws Exception {
            RagConfiguration stored = pgVector("${vault:db-pass}");
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            names("default");
            when(ragStore.getCurrentResourceId(KB)).thenThrow(new IllegalStateException("database down"));

            Response response = rest.deleteRag(KB, 1, false, true);

            assertEquals(200, response.getStatus());
            verify(ragStore).delete(KB, 1);
            assertEquals(1, warnings(response).size());
            assertTrue(warnings(response).get(0).contains("could not be checked"), warnings(response).get(0));
            verify(sources, never()).removeSchedules(any(), any(), any());
            verify(sources, never()).owesARemoval(any());
        }

        @Test
        @DisplayName("after a permanent delete no version is left, so the clean-up does not depend on reading one")
        void permanentDeleteNeedsNoVersionCheck() throws Exception {
            RagConfiguration stored = pgVector("${vault:db-pass}");
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names("default");
            var current = mock(IResourceStore.IResourceId.class);
            when(current.getVersion()).thenReturn(1);
            var deleted = new AtomicBoolean();
            when(ragStore.getCurrentResourceId(KB)).thenAnswer(inv -> {
                if (deleted.get()) {
                    throw new IllegalStateException("database down");
                }
                return current;
            });
            doAnswer(inv -> {
                deleted.set(true);
                return null;
            }).when(ragStore).deleteAllPermanently(KB);

            assertNull(rest.deleteRag(KB, 1, true, true).getEntity());

            verify(sources).removeSchedules(KB, stored, PINNED);
        }

        @Test
        @DisplayName("a caller who may not open the store learns that an earlier removal is on record, without a store named")
        void earlierRemovalIsSaidToANonMember() throws Exception {
            RagConfiguration stored = pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}");
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            names(FOREIGN_TENANT);
            gone();
            when(sources.owesARemoval(KB)).thenReturn(true).thenThrow(new IllegalStateException("database down"));

            List<String> onRecord = warnings(rest.deleteRag(KB, 1, false, false));
            List<String> unreadable = warnings(rest.deleteRag(KB, 1, false, false));

            assertEquals(1, onRecord.size());
            assertTrue(onRecord.get(0).contains("on record") && !onRecord.get(0).contains("pgvector"), onRecord.get(0));
            assertEquals(1, unreadable.size());
            assertTrue(unreadable.get(0).contains("could not be checked"), unreadable.get(0));
        }

        @Test
        @DisplayName("a permanent delete of one that is already deleted names a removal that is still on record")
        void repeatedDeleteNamesWhatIsOnRecord() throws Exception {
            when(ragStore.read(eq(KB), anyInt())).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            gone();
            when(sources.owesARemoval(KB)).thenReturn(true);

            List<String> warnings = warnings(rest.deleteRag(KB, 1, true, true));

            assertEquals(1, warnings.size());
            assertTrue(warnings.get(0).contains("on record"), warnings.get(0));
        }

        @ParameterizedTest(name = "permanent: {0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("a knowledge base that could not be read before it was deleted is not answered as if its content were gone")
        void unreadableConfigurationIsSaid(boolean permanent) throws Exception {
            when(ragStore.read(eq(KB), anyInt())).thenThrow(new IllegalStateException("not readable"));
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(pgVector("${vault:db-pass}"));
            var current = mock(IResourceStore.IResourceId.class);
            when(current.getVersion()).thenReturn(1);
            var deleted = new AtomicBoolean();
            when(ragStore.getCurrentResourceId(KB)).thenAnswer(inv -> {
                if (deleted.get()) {
                    throw new IResourceStore.ResourceNotFoundException("gone");
                }
                return current;
            });
            doAnswer(inv -> {
                deleted.set(true);
                return null;
            }).when(ragStore).delete(KB, 1);
            doAnswer(inv -> {
                deleted.set(true);
                return null;
            }).when(ragStore).deleteAllPermanently(KB);

            List<String> warnings = warnings(rest.deleteRag(KB, 1, permanent, true));

            assertEquals(1, warnings.size());
            assertTrue(warnings.get(0).contains("could not be checked"), warnings.get(0));
        }

        @Test
        @DisplayName("a member's delete opens the store as before and answers without a body")
        void memberDeleteIsUnchanged() throws Exception {
            RagConfiguration stored = personal(pgVector("${vault:db-pass}"));
            stored.setSources(new ArrayList<>(List.of(crawl())));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            names("default");
            gone();

            Response response = rest.deleteRag(KB, 1, false, false);

            verify(sources).removeSchedules(KB, stored, PINNED);
            verify(stores).removeKnowledgeBaseVectors(KB, stored, PINNED.binding());
            assertNull(response.getEntity());
            verifyNoInteractions(adminActions);
        }

        @ParameterizedTest(name = "permanent: {0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("the store parameters are judged as the removal would use them: a variable changed meanwhile opens nothing")
        void judgedByTheBindingUsed(boolean permanent) throws Exception {
            RagConfiguration stored = personal(pgVector("${vars:db-pass}"));
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            when(ragStore.readNewestIncludingDeleted(KB)).thenReturn(stored);
            names("default");
            when(checker.referencedTenantsOf(PINNED.binding())).thenReturn(Set.of(FOREIGN_TENANT));
            gone();

            assertEquals(1, warnings(rest.deleteRag(KB, 1, permanent, true)).size());

            verify(sources, atLeastOnce()).eraseContentWithoutStore(KB, stored);
            verify(sources, never()).eraseContent(any(), any(), any());
            verify(sources, never()).removeSchedules(any(), any(), any());
            verify(stores, never()).removeKnowledgeBaseVectors(any(), any(), any());
        }

        @Test
        @DisplayName("a shared knowledge base without sources keeps its vectors on every delete, so nothing is reported as left")
        void sharedKnowledgeBaseWithoutSourcesReportsNothing() throws Exception {
            RagConfiguration stored = pgVector("${vault:" + FOREIGN_TENANT + "/db-pass}");
            when(ragStore.read(eq(KB), anyInt())).thenReturn(stored);
            names(FOREIGN_TENANT);
            gone();

            Response response = rest.deleteRag(KB, 1, false, false);

            assertNull(response.getEntity());
            verify(stores, never()).removeKnowledgeBaseVectors(any(), any());
        }
    }
}
