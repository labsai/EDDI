/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.a2a;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentCardServiceTest {

    private IAgentStore restAgentStore;
    private IDocumentDescriptorStore documentDescriptorStore;
    private AgentCardService service;

    @BeforeEach
    void setUp() {
        restAgentStore = mock(IAgentStore.class);
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        service = new AgentCardService(
                restAgentStore,
                documentDescriptorStore,
                "http://localhost:7070",
                false,
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
    }

    /** An auth-enabled service with the two public-endpoint knobs under test. */
    private AgentCardService authServiceWith(String oidcAuthServerUrl, String publicTokenEndpoint,
                                             String keycloakPublicUrl) {
        return new AgentCardService(
                restAgentStore,
                documentDescriptorStore,
                "http://localhost:7070",
                true,
                Optional.ofNullable(oidcAuthServerUrl),
                Optional.ofNullable(publicTokenEndpoint),
                Optional.ofNullable(keycloakPublicUrl));
    }

    /**
     * Which issuer an Agent Card advertises.
     * <p>
     * The card is fetched anonymously by peers outside this deployment, so
     * {@code quarkus.oidc.auth-server-url} — the address <em>EDDI</em> uses, an
     * in-cluster Service under Helm — is the wrong thing to publish. These pin the
     * resolution order, including the fallback that keeps every deployment which
     * configures neither knob exactly where it was.
     */
    @Nested
    class PublicIssuerUrl {

        private static final String INTERNAL = "http://keycloak:8080/realms/eddi";

        /**
         * The reason this property is the *endpoint* and not the issuer. It briefly was
         * the issuer, and the Keycloak path was appended to whatever it named — so an
         * operator on Okta or Auth0 got their issuer with
         * {@code /protocol/openid-connect/token} stapled on, which is not their token
         * endpoint. The property did not do the job it was documented as doing.
         */
        @Test
        void anExplicitTokenEndpointIsAdvertisedVerbatim() {
            var service = authServiceWith(INTERNAL, "https://example.okta.com/oauth2/default/v1/token",
                    "http://localhost:8180");

            assertEquals("https://example.okta.com/oauth2/default/v1/token",
                    service.advertisedTokenEndpoint());
        }

        @Test
        void anExplicitTokenEndpointNeverGainsTheKeycloakPath() {
            var service = authServiceWith(INTERNAL, "https://example.okta.com/oauth2/default/v1/token", null);

            assertFalse(service.advertisedTokenEndpoint().contains("openid-connect/token"),
                    "the Keycloak path must not be appended to an endpoint the operator gave in full");
        }

        @Test
        void keycloakPublicUrlIsGraftedOntoTheRealmPath() {
            // The shipped authenticated deployments: Helm requires eddi.oidc.publicUrl
            // and the auth compose profile sets EDDI_KEYCLOAK_PUBLIC_URL, so both are
            // correct without any new configuration.
            var service = authServiceWith(INTERNAL, null, "http://localhost:8180");

            assertEquals("http://localhost:8180/realms/eddi", service.publicIssuerUrl());
        }

        @Test
        void trailingSlashOnThePublicUrlDoesNotDoubleUp() {
            var service = authServiceWith(INTERNAL, null, "http://localhost:8180/");

            assertEquals("http://localhost:8180/realms/eddi", service.publicIssuerUrl());
        }

        @Test
        void fallsBackToTheConfiguredIssuerWhenNeitherIsSet() {
            // The externally hosted IdP case, where EDDI and its peers reach the
            // issuer by the same name. Nothing changes for a deployment that has not
            // opted in.
            var service = authServiceWith(INTERNAL, null, null);

            assertEquals(INTERNAL, service.publicIssuerUrl());
        }

        @Test
        void nullWhenOidcIsNotConfiguredAtAll() {
            assertNull(authServiceWith(null, null, null).publicIssuerUrl());
            assertNull(authServiceWith(null, null, null).advertisedTokenEndpoint());
        }

        @Test
        void derivedEndpointKeepsTheKeycloakPath() {
            // Stated rather than glossed: with no explicit endpoint, EDDI assumes
            // Keycloak — which is what every shipped authenticated deployment runs.
            var service = authServiceWith(INTERNAL, null, "http://localhost:8180");

            assertEquals("http://localhost:8180/realms/eddi/protocol/openid-connect/token",
                    service.advertisedTokenEndpoint());
        }

        @Test
        void theCardAdvertisesTheGraftedTokenEndpoint() {
            var service = authServiceWith(INTERNAL, null, "http://localhost:8180");
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);

            var card = service.buildAgentCard("a1", config, 1);

            assertEquals("http://localhost:8180/realms/eddi/protocol/openid-connect/token",
                    card.authentication().credentials());
        }
    }

    // --- getDefaultAgentCard ---

    @Nested
    class GetDefaultAgentCard {

        /**
         * {@code /.well-known/agent.json} is anonymous, so the work one unauthenticated
         * GET can provoke is part of its contract. This used to call
         * {@code listA2AAgents()} and take element zero, building — and discarding — a
         * card for every other A2A-enabled agent: three store reads apiece, up to a
         * hundred candidates.
         */
        @Test
        void stopsAtTheFirstA2AEnabledAgent() throws Exception {
            var descriptors = new ArrayList<DocumentDescriptor>();
            for (int i = 0; i < 25; i++) {
                var descriptor = new DocumentDescriptor();
                descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/agent" + i + "?version=1"));
                descriptors.add(descriptor);
            }
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.agent"), anyString(), anyInt(), anyInt(), anyBoolean()))
                    .thenReturn(descriptors);

            var config = new AgentConfiguration();
            config.setA2aEnabled(true);
            when(restAgentStore.getCurrentResourceId(anyString()))
                    .thenReturn(new IResourceStore.IResourceId() {
                        @Override
                        public String getId() {
                            return "agent0";
                        }

                        @Override
                        public Integer getVersion() {
                            return 1;
                        }
                    });
            when(restAgentStore.read(anyString(), anyInt())).thenReturn(config);

            assertNotNull(service.getDefaultAgentCard(agentId -> true));

            // One candidate resolved, not twenty-five. Asserting the store calls rather
            // than the returned card is the point: the card was always correct, the
            // cost was not.
            verify(restAgentStore, times(1)).read(anyString(), anyInt());
        }

        @Test
        void returnsNullWhenNoAgentIsA2AEnabled() throws Exception {
            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/agent0?version=1"));
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.agent"), anyString(), anyInt(), anyInt(), anyBoolean()))
                    .thenReturn(List.of(descriptor));

            var config = new AgentConfiguration();
            config.setA2aEnabled(false);
            when(restAgentStore.getCurrentResourceId(anyString()))
                    .thenReturn(new IResourceStore.IResourceId() {
                        @Override
                        public String getId() {
                            return "agent0";
                        }

                        @Override
                        public Integer getVersion() {
                            return 1;
                        }
                    });
            when(restAgentStore.read(anyString(), anyInt())).thenReturn(config);

            assertNull(service.getDefaultAgentCard(agentId -> true));
        }

        /**
         * A1: with no A2A-enabled agent the first-match shortcut never stops, so each
         * anonymous GET scanned every candidate. The scan result — empty included — is
         * now reused for a short window.
         */
        @Test
        void repeatedAnonymousRequestsWithNoA2AAgent_scanTheStoreOnce() throws Exception {
            var descriptors = new ArrayList<DocumentDescriptor>();
            for (int i = 0; i < 100; i++) {
                var descriptor = new DocumentDescriptor();
                descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/agent" + i + "?version=1"));
                descriptors.add(descriptor);
            }
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.agent"), anyString(), anyInt(), anyInt(), anyBoolean()))
                    .thenReturn(descriptors);
            when(restAgentStore.getCurrentResourceId(anyString())).thenReturn(null);

            for (int i = 0; i < 50; i++) {
                assertNull(service.getDefaultAgentCard(agentId -> true));
            }

            verify(documentDescriptorStore, times(1)).readDescriptors(eq("ai.labs.agent"), anyString(), anyInt(), anyInt(),
                    anyBoolean());
            verify(restAgentStore, times(100)).getCurrentResourceId(anyString());

            service.invalidateRoster();
            assertNull(service.getDefaultAgentCard(agentId -> true));
            verify(documentDescriptorStore, times(2)).readDescriptors(eq("ai.labs.agent"), anyString(), anyInt(), anyInt(),
                    anyBoolean());
        }
    }

    // --- getAgentCard ---

    @Nested
    class GetAgentCard {

        @Test
        void returnsNull_whenNoResourceId() throws Exception {
            when(restAgentStore.getCurrentResourceId("agent-1")).thenReturn(null);
            assertNull(service.getAgentCard("agent-1"));
        }

        @Test
        void returnsNull_whenConfigNull() throws Exception {
            var resourceId = new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return "agent-1";
                }
                @Override
                public Integer getVersion() {
                    return 1;
                }
            };
            when(restAgentStore.getCurrentResourceId("agent-1")).thenReturn(resourceId);
            when(restAgentStore.read("agent-1", 1)).thenReturn(null);
            assertNull(service.getAgentCard("agent-1"));
        }

        @Test
        void returnsNull_whenNotA2aEnabled() throws Exception {
            var config = new AgentConfiguration();
            config.setA2aEnabled(false);
            var resourceId = new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return "agent-1";
                }
                @Override
                public Integer getVersion() {
                    return 1;
                }
            };
            when(restAgentStore.getCurrentResourceId("agent-1")).thenReturn(resourceId);
            when(restAgentStore.read("agent-1", 1)).thenReturn(config);
            assertNull(service.getAgentCard("agent-1"));
        }

        @Test
        void returnsCard_whenA2aEnabled() throws Exception {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);
            config.setDescription("My agent");
            var resourceId = new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return "agent-1";
                }
                @Override
                public Integer getVersion() {
                    return 1;
                }
            };
            when(restAgentStore.getCurrentResourceId("agent-1")).thenReturn(resourceId);
            when(restAgentStore.read("agent-1", 1)).thenReturn(config);

            var card = service.getAgentCard("agent-1");
            assertNotNull(card);
            // No descriptor for this id, so the card falls back to the id form.
            assertEquals("EDDI Agent agent-1", card.name());
            assertEquals("My agent", card.description());
            assertTrue(card.url().contains("agent-1"));
            assertEquals("EDDI", card.provider().organization());
        }

        /**
         * A2A Agent Cards are how other systems discover what an agent <em>is</em>, and
         * every card announced "EDDI Agent &lt;uuid&gt;" — the raw id, for every agent.
         * The operator-given name lives on the DocumentDescriptor, not on
         * AgentConfiguration, which is why it was never reached for.
         */
        @Test
        void usesTheDescriptorName_whenTheAgentHasOne() throws Exception {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);
            config.setDescription("My agent");

            var resourceId = new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return "agent-1";
                }

                @Override
                public Integer getVersion() {
                    return 1;
                }
            };
            when(restAgentStore.getCurrentResourceId("agent-1")).thenReturn(resourceId);
            when(restAgentStore.read("agent-1", 1)).thenReturn(config);

            var descriptor = new DocumentDescriptor();
            descriptor.setName("Refund Specialist");
            when(documentDescriptorStore.readDescriptor("agent-1", 1)).thenReturn(descriptor);

            assertEquals("Refund Specialist", service.getAgentCard("agent-1").name());
        }

        @Test
        void fallsBackToTheIdForm_whenTheDescriptorIsUnnamed() throws Exception {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);

            var resourceId = new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return "agent-2";
                }

                @Override
                public Integer getVersion() {
                    return 1;
                }
            };
            when(restAgentStore.getCurrentResourceId("agent-2")).thenReturn(resourceId);
            when(restAgentStore.read("agent-2", 1)).thenReturn(config);
            when(documentDescriptorStore.readDescriptor("agent-2", 1)).thenReturn(new DocumentDescriptor());

            assertEquals("EDDI Agent agent-2", service.getAgentCard("agent-2").name());
        }

        @Test
        void returnsNull_onException() throws Exception {
            when(restAgentStore.getCurrentResourceId("bad"))
                    .thenThrow(new RuntimeException("DB error"));
            assertNull(service.getAgentCard("bad"));
        }
    }

    // --- buildAgentCard ---

    @Nested
    class BuildAgentCard {

        @Test
        void defaultSkill_whenNoSkillsConfigured() {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);

            var card = service.buildAgentCard("a1", config, 1);
            assertEquals(1, card.skills().size());
            assertEquals("chat", card.skills().get(0).id());
        }

        @Test
        void customSkills() {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);
            config.setA2aSkills(List.of("Translation", "Code Review"));

            var card = service.buildAgentCard("a2", config, 1);
            assertEquals(2, card.skills().size());
            assertEquals("translation", card.skills().get(0).id());
            assertEquals("code-review", card.skills().get(1).id());
        }

        @Test
        void noAuth_whenDisabled() {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);

            var card = service.buildAgentCard("a3", config, 1);
            assertNull(card.authentication());
        }

        @Test
        void withAuth_whenEnabled() {
            var authService = authServiceWith("http://keycloak:8080/realms/eddi", null, null);

            var config = new AgentConfiguration();
            config.setA2aEnabled(true);

            var card = authService.buildAgentCard("a4", config, 1);
            assertNotNull(card.authentication());
            assertEquals(List.of("Bearer"), card.authentication().schemes());
            assertTrue(card.authentication().credentials().contains("openid-connect/token"));
        }

        /** The A2A 1.0 shape: a oneof-wrapped scheme, and a requirement naming it. */
        @Test
        @SuppressWarnings("unchecked")
        void withAuth_declaresA10SecurityScheme() {
            var authService = authServiceWith("http://keycloak:8080/realms/eddi", null, null);
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);

            var card = authService.buildAgentCard("a4", config, 1);

            var bearer = (Map<String, Object>) card.securitySchemes().get(AgentCardService.BEARER_SCHEME);
            var http = (Map<String, Object>) bearer.get("httpAuthSecurityScheme");
            assertEquals("Bearer", http.get("scheme"));
            var oidc = (Map<String, Object>) card.securitySchemes().get(AgentCardService.OIDC_SCHEME);
            assertEquals("http://keycloak:8080/realms/eddi/.well-known/openid-configuration",
                    ((Map<String, Object>) oidc.get("openIdConnectSecurityScheme")).get("openIdConnectUrl"));
            var requirement = (Map<String, Object>) card.securityRequirements().getFirst().get("schemes");
            assertTrue(requirement.containsKey(AgentCardService.BEARER_SCHEME));
        }

        @Test
        void defaultDescription_whenNone() {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);

            var card = service.buildAgentCard("a5", config, 1);
            assertEquals("EDDI conversational AI agent", card.description());
        }

        @Test
        void capabilities() {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);

            var card = service.buildAgentCard("a6", config, 1);
            assertTrue(card.capabilities().streaming(), "message/stream and SendStreamingMessage are served");
            assertFalse(card.capabilities().pushNotifications());
            assertFalse(card.capabilities().extendedAgentCard());
        }

        /**
         * One card for both protocol versions: a 1.0 client reads supportedInterfaces,
         * a 0.3 client reads url / protocolVersion / preferredTransport.
         */
        @Test
        void servesBothProtocolVersions() {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);

            var card = service.buildAgentCard("a7", config, 1);

            assertEquals(List.of("1.0", "0.3"), card.supportedInterfaces().stream().map(A2AModels.AgentInterface::protocolVersion).toList());
            card.supportedInterfaces().forEach(iface -> {
                assertEquals("JSONRPC", iface.protocolBinding());
                assertEquals(card.url(), iface.url());
            });
            assertEquals("0.3.0", card.protocolVersion());
            assertEquals("JSONRPC", card.preferredTransport());
            assertEquals(List.of("text/plain", "application/json"), card.defaultInputModes());
            assertEquals(List.of("text/plain"), card.defaultOutputModes());
            assertEquals("EDDI", card.provider().organization());
            card.skills().forEach(skill -> assertFalse(skill.tags() == null || skill.tags().isEmpty(), "1.0 requires tags on every skill"));
            assertNull(card.securitySchemes(), "no security is declared while the endpoint asks for none");
        }

        @Test
        void configuredSkillsCarryTheirIdAsTag() {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);
            config.setA2aSkills(List.of("Order Tracking"));

            var skill = service.buildAgentCard("a8", config, 1).skills().getFirst();

            assertEquals("order-tracking", skill.id());
            assertEquals(List.of("order-tracking"), skill.tags());
        }
    }

    /**
     * A6-3: who may see a card is decided per request, over a cache every caller
     * shares.
     */
    @Nested
    class CallerAccess {

        private void storeTwoA2AAgents() throws Exception {
            var descriptors = new ArrayList<DocumentDescriptor>();
            for (String id : List.of("private-agent", "published-agent")) {
                var descriptor = new DocumentDescriptor();
                descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + id + "?version=1"));
                descriptors.add(descriptor);
            }
            when(documentDescriptorStore.readDescriptors(eq("ai.labs.agent"), anyString(), anyInt(), anyInt(), anyBoolean()))
                    .thenReturn(descriptors);
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);
            var version = mock(IResourceStore.IResourceId.class);
            when(version.getVersion()).thenReturn(1);
            when(restAgentStore.getCurrentResourceId(anyString())).thenReturn(version);
            when(restAgentStore.read(anyString(), anyInt())).thenReturn(config);
        }

        private List<String> urls(List<A2AModels.AgentCard> cards) {
            return cards.stream().map(card -> card.url().substring(card.url().lastIndexOf('/') + 1)).toList();
        }

        @Test
        void aWarmRosterIsStillFilteredForTheNextCaller() throws Exception {
            storeTwoA2AAgents();

            assertEquals(List.of("private-agent", "published-agent"), urls(service.listA2AAgents(agentId -> true)));
            assertEquals(List.of("published-agent"), urls(service.listA2AAgents("published-agent"::equals)));
            assertEquals(List.of(), service.listA2AAgents(agentId -> false));
            // ... and a caller who may see nothing leaves the full roster for the next one.
            assertEquals(2, service.listA2AAgents(agentId -> true).size());

            verify(documentDescriptorStore, times(1)).readDescriptors(eq("ai.labs.agent"), anyString(), anyInt(), anyInt(), anyBoolean());
        }

        @Test
        void theDefaultCardSkipsAgentsAnAnonymousCallerMayNotUse() throws Exception {
            storeTwoA2AAgents();

            var card = service.getDefaultAgentCard("published-agent"::equals);

            assertEquals(List.of("published-agent"), urls(List.of(card)));
            verify(restAgentStore, never()).read(eq("private-agent"), anyInt());
        }

        @Test
        void noDefaultCardWhenNothingIsPublished() throws Exception {
            storeTwoA2AAgents();

            assertNull(service.getDefaultAgentCard(agentId -> false));
        }

        @Test
        void anAgentUnpublishedSinceTheScanIsNotServedFromTheCache() throws Exception {
            storeTwoA2AAgents();
            assertEquals(List.of("private-agent"), urls(List.of(service.getDefaultAgentCard(agentId -> true))));

            assertEquals(List.of("published-agent"), urls(List.of(service.getDefaultAgentCard("published-agent"::equals))));
        }
    }

    // --- listA2AAgents ---

    @Nested
    class ListA2AAgents {

        @Test
        void emptyList_whenNoDescriptors() throws Exception {
            when(documentDescriptorStore.readDescriptors("ai.labs.agent", "", 0, 100, false)).thenReturn(null);
            assertTrue(service.listA2AAgents(agentId -> true).isEmpty());
        }

        @Test
        void emptyList_onException() throws Exception {
            when(documentDescriptorStore.readDescriptors("ai.labs.agent", "", 0, 100, false))
                    .thenThrow(new RuntimeException("DB error"));
            assertTrue(service.listA2AAgents(agentId -> true).isEmpty());
        }

        @Test
        void skipsDescriptors_withNullResource() throws Exception {
            var desc = new DocumentDescriptor();
            desc.setResource(null);
            when(documentDescriptorStore.readDescriptors("ai.labs.agent", "", 0, 100, false)).thenReturn(List.of(desc));
            assertTrue(service.listA2AAgents(agentId -> true).isEmpty());
        }

        @Test
        void skipsDescriptors_withEmptyPath() throws Exception {
            var desc = new DocumentDescriptor();
            desc.setResource(URI.create("eddi://ai.labs.agent"));
            when(documentDescriptorStore.readDescriptors("ai.labs.agent", "", 0, 100, false)).thenReturn(List.of(desc));
            assertTrue(service.listA2AAgents(agentId -> true).isEmpty());
        }
    }

    /**
     * White-labeling: a card names the deployment's product where it used to say
     * EDDI — the provider, the fallback name and description, the default skill and
     * the token description — and reads the brand per card, so a rebrand needs no
     * restart.
     */
    @Nested
    class Branded {

        private AgentCardService branded(boolean auth, Supplier<String> productName) {
            return new AgentCardService(restAgentStore, documentDescriptorStore, "http://localhost:7070", auth,
                    Optional.of("http://kc:8080/realms/eddi"), Optional.empty(), Optional.empty(), "6.6.0", productName);
        }

        @Test
        void namesTheProductInsteadOfEddi() {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);

            var card = branded(true, () -> "Acme Assist").buildAgentCard("agent-9", config, 1);

            assertEquals("Acme Assist", card.provider().organization());
            assertEquals("http://localhost:7070", card.provider().url());
            assertEquals("Acme Assist Agent agent-9", card.name());
            assertEquals("Acme Assist conversational AI agent", card.description());
            assertEquals("General conversational AI agent powered by Acme Assist", card.skills().getFirst().description());
            @SuppressWarnings("unchecked")
            var bearer = (Map<String, Object>) ((Map<String, Object>) card.securitySchemes().get(AgentCardService.BEARER_SCHEME))
                    .get("httpAuthSecurityScheme");
            assertTrue(String.valueOf(bearer.get("description")).startsWith("An OIDC access token for this Acme Assist deployment"));
        }

        @Test
        void followsARebrandWithoutARestart() {
            var name = new String[]{"Acme Assist"};
            var service = branded(false, () -> name[0]);
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);
            assertEquals("Acme Assist", service.buildAgentCard("a", config, 1).provider().organization());
            name[0] = "Zebra Labs";
            assertEquals("Zebra Labs", service.buildAgentCard("a", config, 1).provider().organization());
        }

        @Test
        void anUnreadableBrandStillServesTheCardUnderTheEddiName() {
            var config = new AgentConfiguration();
            config.setA2aEnabled(true);
            var card = branded(false, () -> {
                throw new IllegalStateException("store down");
            }).buildAgentCard("a", config, 1);
            assertEquals("EDDI", card.provider().organization());
            assertEquals("EDDI Agent a", card.name());
        }
    }
}
