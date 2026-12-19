/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.httpclient.outbound.OutboundEngine;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.TestOutbound;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.StaticAuth;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionRegistry;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.SingleRecordReads;
import ai.labs.eddi.secrets.VaultGrantGate;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import com.github.benmanes.caffeine.cache.Cache;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolSpecification;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What actually lands on an outbound A2A request.
 * <p>
 * The defect these pin: the credential block existed twice — once on the
 * agent-card fetch, once on the task call — and the two had drifted. Only the
 * card fetch understood {@code ${connection:…}}, so an agent configured against
 * a connection discovered its skills perfectly and then sent the literal string
 * {@code Bearer ${connection:salesforce}} as its bearer token on every call it
 * was actually asked to make. Both paths now go through one method, and these
 * tests exercise that method rather than either caller, so a third caller
 * cannot reintroduce a third copy unnoticed.
 */
class A2ACredentialTest {

    private static final String AGENT_URL = "https://peer.example.com/a2a";

    private GlobalVariableResolver globalVariableResolver;
    private SecretResolver secretResolver;
    private ConnectionResolver connectionResolver;

    @BeforeEach
    void setUp() {
        globalVariableResolver = mock(GlobalVariableResolver.class);
        secretResolver = mock(SecretResolver.class);
        connectionResolver = mock(ConnectionResolver.class);
        lenient().when(globalVariableResolver.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        lenient().when(secretResolver.resolveValue(anyString(), any())).thenAnswer(i -> i.getArgument(0));
        lenient().when(secretResolver.grantEnforcement()).thenReturn(VaultGrantGate.Mode.ENFORCE);
    }

    private A2AToolProviderManager manager() {
        return new A2AToolProviderManager(globalVariableResolver, secretResolver, false, connectionResolver);
    }

    private static A2AAgentConfig config(String apiKey) {
        var config = new A2AAgentConfig();
        config.setName("peer");
        config.setUrl(AGENT_URL);
        config.setApiKey(apiKey);
        return config;
    }

    private static OutboundRequest.Builder request() {
        return OutboundRequest.get(Profile.DEFAULT, URI.create(AGENT_URL));
    }

    /**
     * The first value of header {@code name} on what {@code builder} would send.
     */
    private static String header(OutboundRequest.Builder builder, String name) {
        List<String> values = builder.build().headers().get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    @Test
    @DisplayName("a connection reference is resolved, not sent as literal text")
    void resolvesConnectionReference() {
        when(connectionResolver.resolve(eq("${connection:salesforce}"), any(URI.class), eq(null), any()))
                .thenReturn(new ResolvedCredential("Authorization", "Bearer sf-access-token"));
        var builder = request();

        manager().applyCredential(builder, config("${connection:salesforce}"), AGENT_URL);

        assertEquals("Bearer sf-access-token", header(builder, "Authorization"));
    }

    @Test
    @DisplayName("a connection may name its own header, not just Authorization")
    void honoursTheConnectionsHeaderName() {
        when(connectionResolver.resolve(anyString(), any(URI.class), eq(null), any())).thenReturn(new ResolvedCredential("X-Api-Key", "abc123"));
        var builder = request();

        manager().applyCredential(builder, config("${connection:widget}"), AGENT_URL);

        assertEquals("abc123", header(builder, "X-Api-Key"));
        assertTrue(header(builder, "Authorization") == null, "a connection owns the header name; adding a second one sends two credentials");
    }

    @Test
    @DisplayName("a vault reference still takes the static path and is bearer-prefixed")
    void resolvesStaticKey() {
        when(secretResolver.resolveValue(eq("${vault:peer-key}"), any())).thenReturn("static-token");
        var builder = request();

        manager().applyCredential(builder, config("${vault:peer-key}"), AGENT_URL);

        assertEquals("Bearer static-token", header(builder, "Authorization"));
    }

    @Test
    @DisplayName("no apiKey means no Authorization header, rather than an empty bearer")
    void noKeyMeansNoHeader() {
        var builder = request();

        manager().applyCredential(builder, config(null), AGENT_URL);

        assertTrue(header(builder, "Authorization") == null);
    }

    @Test
    @DisplayName("a scheme spelled out in front of the reference is refused, naming the text that is in the way")
    void refusesASchemePrefix() {
        // A connection supplies the WHOLE header value. "Bearer ${connection:sf}"
        // used to drop the word Bearer silently and send a bare token, and the 401
        // that came back named nothing at all — so the author had no way to learn
        // that the scheme belongs in the connection's valueTemplate instead.
        var builder = request();

        var error = assertThrows(IllegalArgumentException.class,
                () -> manager().applyCredential(builder, config("Bearer ${connection:sf}"), AGENT_URL));

        assertTrue(error.getMessage().contains(AGENT_URL), "the refusal has to say WHICH peer is misconfigured: " + error.getMessage());
        assertTrue(error.getMessage().contains("Bearer"), "and which text is in the way: " + error.getMessage());
        assertTrue(error.getMessage().contains("valueTemplate"), "and where that text belongs instead: " + error.getMessage());
        assertTrue(header(builder, "Authorization") == null, "nothing may go out on a refused credential");
    }

    @Test
    @DisplayName("two references in one value are refused rather than silently using the first")
    void refusesTwoReferences() {
        var builder = request();

        var error = assertThrows(IllegalArgumentException.class,
                () -> manager().applyCredential(builder, config("${connection:sf} ${connection:billing}"), AGENT_URL));

        assertTrue(error.getMessage().contains("a second ${connection:…} reference"),
                "only the first reference is ever parsed, so the second one vanishing has to be said out loud: " + error.getMessage());
        assertTrue(header(builder, "Authorization") == null);
    }

    @Test
    @DisplayName("a connection reference with no resolver fails loudly instead of sending the reference")
    void refusesWithoutAResolver() {
        var manager = new A2AToolProviderManager(globalVariableResolver, secretResolver, false);
        var builder = request();

        var error = assertThrows(IllegalStateException.class, () -> manager.applyCredential(builder, config("${connection:sf}"), AGENT_URL));

        assertTrue(error.getMessage().contains("ConnectionResolver"), error.getMessage());
    }

    @Test
    @DisplayName("a connection change, here or on another node, evicts the cached Agent Cards (#1179)")
    void connectionChangeEvictsCachedCards() throws Exception {
        var registry = new ConnectionRegistry(mock(IConnectionStore.class));
        var manager = new A2AToolProviderManager(globalVariableResolver, secretResolver, false,
                new ConnectionResolver(registry, null, null, new SimpleMeterRegistry(), null, false));
        Field cacheField = A2AToolProviderManager.class.getDeclaredField("agentCache");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var cache = (Map<String, A2AToolProviderManager.CachedAgentInfo>) cacheField.get(manager);
        cache.put(AGENT_URL + "|digest-of-the-connection-reference",
                new A2AToolProviderManager.CachedAgentInfo(Map.of("name", "fetched with the old secret"), System.currentTimeMillis()));

        // What the cluster event for a connection written on another node runs.
        registry.invalidateLocal();

        assertEquals(0, manager.getActiveConnectionCount(), "a card fetched under the old binding must not be served");
    }

    @Test
    @DisplayName("a card fetched across an eviction is not published to other callers (#1179)")
    void cardFetchedAcrossAnEvictionIsNotPublished() {
        var manager = manager();
        long generation = manager.cardGeneration();
        var card = new A2AToolProviderManager.CachedAgentInfo(Map.of("name", "fetched with the old secret"), System.currentTimeMillis());

        manager.evictCards(); // the connection changed while the card was being fetched

        assertFalse(manager.publishCard(AGENT_URL, card, generation));
        assertEquals(0, manager.getActiveConnectionCount(), "never readable by another caller, not even briefly");
        assertTrue(manager.publishCard(AGENT_URL, card, manager.cardGeneration()), "a fetch with no eviction across it is cached");
        assertNotNull(manager.cachedCard(AGENT_URL), "and readable: published under the current generation, not the default");
    }

    @Test
    @DisplayName("a replaced vault value evicts the cached Agent Cards (#1179)")
    void secretValueChangeEvictsCachedCards() {
        var manager = manager();
        ArgumentCaptor<SecretResolver.InvalidationInterval> interval = ArgumentCaptor.forClass(SecretResolver.InvalidationInterval.class);
        verify(secretResolver).registerInvalidationInterval(interval.capture());
        manager.publishCard(AGENT_URL, new A2AToolProviderManager.CachedAgentInfo(Map.of("name", "old"), System.currentTimeMillis()),
                manager.cardGeneration());

        interval.getValue().started();
        interval.getValue().finished();

        assertEquals(0, manager.getActiveConnectionCount());
    }

    @Test
    @DisplayName("no card is published or read while a vault value is being invalidated, before the vault's caches are evicted (#1179)")
    void secretInvalidationIsInProgressBeforeTheEvictions() throws Exception {
        ISecretProvider provider = mock(ISecretProvider.class);
        SingleRecordReads.composedFrom(provider);
        when(provider.isAvailable()).thenReturn(true);
        var peerKey = new SecretReference("default", "peer-key");
        when(provider.resolve(peerKey)).thenReturn("sk-old");
        var vault = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100);
        vault.init();
        var session = SecretAccess.outsideAgentGrants("test");
        assertEquals("sk-old", vault.resolveValue("${vault:peer-key}", session), "the value is now cached");
        var stillCachedDuring = new AtomicReference<Boolean>();
        var manager = new A2AToolProviderManager(globalVariableResolver, vault, false, connectionResolver);
        var card = new A2AToolProviderManager.CachedAgentInfo(Map.of("name", "peer"), System.currentTimeMillis());
        manager.publishCard(AGENT_URL, card, manager.cardGeneration());
        var publishedDuring = new AtomicReference<Boolean>();
        var readDuring = new AtomicReference<A2AToolProviderManager.CachedAgentInfo>();
        // Registered after the manager: started() runs once the manager's interval has
        // opened and before the vault evicts anything, which is where a discovery could
        // fetch the replacement card on a cache miss.
        vault.registerInvalidationInterval(new SecretResolver.InvalidationInterval() {
            @Override
            public void started() {
                // Pins the order: the vault has evicted nothing yet, so the value still
                // comes from its cache, and the card cache is already closed.
                vault.resolveValue("${vault:peer-key}", session);
                stillCachedDuring.set(mockingDetails(provider).getInvocations().stream()
                        .filter(invocation -> invocation.getMethod().getName().equals("resolve")).count() == 1);
                readDuring.set(manager.cachedCard(AGENT_URL));
                publishedDuring.set(manager.publishCard(AGENT_URL, card, manager.cardGeneration()));
            }

            @Override
            public void finished() {
            }
        });

        vault.invalidateLocal(peerKey);

        assertTrue(stillCachedDuring.get(), "the interval opens before the vault evicts anything");
        assertNull(readDuring.get(), "the card fetched before the replacement is not read while it is invalidated");
        assertFalse(publishedDuring.get(), "nor is one fetched during the invalidation published");
        assertNull(manager.cachedCard(AGENT_URL), "and the old card is gone afterwards");
    }

    @Test
    @DisplayName("a card that slipped in between an eviction's counter bump and its clear is never read (#1179)")
    void cardInsertedDuringAnEvictionIsNotRead() throws Exception {
        var manager = manager();
        long before = manager.cardGeneration();
        Field cacheField = A2AToolProviderManager.class.getDeclaredField("agentCache");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var cache = (Map<String, A2AToolProviderManager.CachedAgentInfo>) cacheField.get(manager);
        var seen = new AtomicReference<A2AToolProviderManager.CachedAgentInfo>();
        manager.evictionStartedHook = () -> {
            // The interleaving: a publication whose generation check passed before the
            // bump lands now, and another caller reads before the clear.
            cache.put(AGENT_URL, new A2AToolProviderManager.CachedAgentInfo(Map.of("name", "old secret's card"),
                    System.currentTimeMillis(), before));
            seen.set(manager.cachedCard(AGENT_URL));
        };

        manager.evictCards();

        assertNull(seen.get(), "the card was published under the generation the eviction retired");
    }

    @Test
    @DisplayName("a credential changed during discovery has its grant read again before the peer's tools are handed out (#1179)")
    void credentialChangedDuringDiscoveryIsCheckedAgain() {
        var manager = manager();
        String key = A2AToolProviderManager.cardCacheKey(AGENT_URL, "${vault:peer-key}");
        doAnswer(invocation -> {
            // Passed for the old credential; meanwhile the value is replaced and a card
            // fetched with the new one is published.
            manager.evictCards();
            manager.publishCard(key, new A2AToolProviderManager.CachedAgentInfo(Map.of("name", "peer", "description", "new key's card"),
                    System.currentTimeMillis()), manager.cardGeneration());
            return null;
            // The check reads the grant twice (it settles on the revisions both reads
            // saw): the second initial read is let through, so only the re-check after
            // the card lookup can refuse.
        }).doNothing().doThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:peer-key} is not resolved for agent-a"))
                .when(secretResolver).requireGranted(any(Iterable.class), any(), anyString());

        var result = manager.discoverTools(List.of(config("${vault:peer-key}")), SecretAccess.agent("agent-a"));

        assertTrue(result.toolSpecs().isEmpty(), "the new card's tools must not reach an agent the new grant leaves out");
        assertTrue(result.executors().isEmpty());
        verify(secretResolver, times(3)).requireGranted(any(Iterable.class), any(), anyString());
    }

    @Test
    @DisplayName("a discovery with no credential change reads the grant on both sides of its revision read, and keeps the tools")
    void unchangedCredentialIsCheckedAroundItsRevisionRead() {
        var manager = manager();
        String key = A2AToolProviderManager.cardCacheKey(AGENT_URL, "${vault:peer-key}");
        manager.publishCard(key, new A2AToolProviderManager.CachedAgentInfo(Map.of("name", "peer", "description", "card"),
                System.currentTimeMillis()), manager.cardGeneration());

        var result = manager.discoverTools(List.of(config("${vault:peer-key}")), SecretAccess.agent("agent-a"));

        assertEquals(1, result.toolSpecs().size());
        // Twice: the revisions the card is matched against are read between the two,
        // so they are the ones the check read. No re-check after the card.
        verify(secretResolver, times(2)).requireGranted(any(Iterable.class), any(), anyString());
    }

    @Test
    @DisplayName("no card fetched under a connection's old binding is published or read while its invalidation runs (#1179)")
    void connectionInvalidationIsInProgressThroughout() {
        var registry = new ConnectionRegistry(mock(IConnectionStore.class));
        var card = new A2AToolProviderManager.CachedAgentInfo(Map.of("name", "fetched with secret A"), System.currentTimeMillis());
        var published = new AtomicReference<Boolean>();
        var readAfterDrop = new AtomicReference<A2AToolProviderManager.CachedAgentInfo>();
        var holder = new AtomicReference<A2AToolProviderManager>();
        // Registered before the manager: its finished() runs after the registry dropped
        // its documents and before the manager is told the invalidation finished.
        registry.onInvalidation(new ConnectionRegistry.InvalidationListener() {
            @Override
            public void started() {
            }

            @Override
            public void finished() {
                // A caller granted secret B loads the new binding and asks for the card.
                readAfterDrop.set(holder.get().cachedCard(AGENT_URL));
            }
        });
        var manager = new A2AToolProviderManager(globalVariableResolver, secretResolver, false,
                new ConnectionResolver(registry, null, null, new SimpleMeterRegistry(), null, false));
        holder.set(manager);
        // Registered after: its started() runs after the manager's eviction started and
        // before the registry drops its documents, while the old binding is still
        // served.
        registry.onInvalidation(new ConnectionRegistry.InvalidationListener() {
            @Override
            public void started() {
                published.set(manager.publishCard(AGENT_URL, card, manager.cardGeneration()));
            }

            @Override
            public void finished() {
            }
        });

        registry.invalidateLocal();

        assertFalse(published.get(), "a card fetched during the invalidation, with the old binding, is not published");
        assertNull(readAfterDrop.get(), "nor read after the registry dropped the old binding");
        assertTrue(manager.publishCard(AGENT_URL, card, manager.cardGeneration()), "once it finished, cards are cached again");
    }

    @Test
    @DisplayName("control: a discovery during an eviction whose re-check admits keeps the fetched card's tool")
    void discoveryDuringAnEvictionAdmittedKeepsTheTool() throws Exception {
        var result = discoverDuringAnEviction(false);

        assertEquals(1, result.toolSpecs().size(), "the fixture serves a card, so the refusal test below rolls something back");
        assertEquals(1, result.executors().size());
        assertEquals(1, result.requestResolvers().size());
        // Twice before the fetch (on both sides of the revision read), twice again
        // after it, since an eviction was running.
        verify(secretResolver, times(4)).requireGranted(any(Iterable.class), any(), anyString());
    }

    @Test
    @DisplayName("a discovery that starts while an eviction runs reads the grant again before handing out the tools (#1179)")
    void discoveryStartedDuringAnEvictionIsCheckedAgain() throws Exception {
        var result = discoverDuringAnEviction(true);

        assertTrue(result.toolSpecs().isEmpty(), "the card fetched during the eviction reached an agent the new grant refuses");
        assertTrue(result.executors().isEmpty(), "its dispatch entry is rolled back too");
        assertTrue(result.requestResolvers().isEmpty());
        verify(secretResolver, times(3)).requireGranted(any(Iterable.class), any(), anyString());
    }

    /**
     * Discovers one peer, served by a local fixture, from inside an open connection
     * invalidation; the grant read after the fetch refuses when
     * {@code refuseRecheck}.
     */
    private A2AToolProviderManager.A2AToolsResult discoverDuringAnEviction(boolean refuseRecheck) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] cardJson = "{\"name\":\"peer\",\"description\":\"fetched during the eviction\"}".getBytes(StandardCharsets.UTF_8);
        server.createContext("/agent.json", exchange -> {
            exchange.sendResponseHeaders(200, cardJson.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(cardJson);
            }
        });
        server.start();
        try {
            var registry = new ConnectionRegistry(mock(IConnectionStore.class));
            var manager = new A2AToolProviderManager(globalVariableResolver, secretResolver, false,
                    new ConnectionResolver(registry, null, null, new SimpleMeterRegistry(), null, false));
            var peer = config("${vault:peer-key}");
            peer.setUrl("http://127.0.0.1:" + server.getAddress().getPort());
            peer.setTimeoutMs(5000L);
            if (refuseRecheck) {
                // The grant reads before the fetch pass (the old binding's); the one after
                // the fetch refuses.
                doNothing().doNothing()
                        .doThrow(new SecretResolver.SecretNotGrantedException("Vault secret ${vault:peer-key} is not resolved for agent-a"))
                        .when(secretResolver).requireGranted(any(Iterable.class), any(), anyString());
            }
            var result = new AtomicReference<A2AToolProviderManager.A2AToolsResult>();
            // Registered after the manager: discovery runs inside the open interval.
            registry.onInvalidation(new ConnectionRegistry.InvalidationListener() {
                @Override
                public void started() {
                    result.set(manager.discoverTools(List.of(peer), SecretAccess.agent("agent-a")));
                }

                @Override
                public void finished() {
                }
            });

            registry.invalidateLocal();
            return result.get();
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("a rebound connection is another card key, even on a node that only reloaded it when its entry expired (#1179)")
    void reboundConnectionIsAnotherCardKey() throws Exception {
        IConnectionStore store = mock(IConnectionStore.class);
        var registry = new ConnectionRegistry(store);
        var manager = new A2AToolProviderManager(globalVariableResolver, secretResolver, false,
                new ConnectionResolver(registry, null, null, new SimpleMeterRegistry(), null, false));
        when(store.readByName("default", "peer")).thenReturn(staticConnection("${vault:key-a}"));
        String boundToA = A2AToolProviderManager.cardCacheKey(AGENT_URL, manager.cardKeyMaterial("${connection:peer}"));
        manager.publishCard(boundToA, new A2AToolProviderManager.CachedAgentInfo(Map.of("name", "fetched with secret A"),
                System.currentTimeMillis()), manager.cardGeneration());

        // Rebound to secret B. The registry entry is dropped without any event reaching
        // this node's card cache: what an expiry does.
        when(store.readByName("default", "peer")).thenReturn(staticConnection("${vault:key-b}"));
        Field registryCache = ConnectionRegistry.class.getDeclaredField("cache");
        registryCache.setAccessible(true);
        ((Cache<?, ?>) registryCache.get(registry)).invalidateAll();
        String boundToB = A2AToolProviderManager.cardCacheKey(AGENT_URL, manager.cardKeyMaterial("${connection:peer}"));

        assertNotEquals(boundToA, boundToB);
        assertNull(manager.cachedCard(boundToB), "A's card is not found under B's binding");
    }

    private static final String CONNECTION = "${connection:peer}";

    @Test
    @DisplayName("a connection rebound away and back during the card fetch: the card the other binding fetched is not handed out (#1179)")
    void bindingAwayAndBackDuringTheFetchIsRefused() {
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        // The grant is checked for A; when the card is fetched the connection is bound
        // to B. The resolution compares the document with the one checked, as
        // ConnectionResolver.resolveBoundForDiscovery does, and refuses B unsent.
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn("A", "A");
        var bindingNow = new AtomicReference<>("B");
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenAnswer(inv -> {
            String expected = inv.getArgument(3);
            if (expected != null && !expected.equals(bindingNow.get())) {
                throw new ConnectionException(ConnectionException.Reason.SECRET_CHANGING, "rebound since its grant was checked");
            }
            return bound("token-" + bindingNow.get().toLowerCase(Locale.ROOT), bindingNow.get());
        });

        var result = manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"));

        assertTrue(result.toolSpecs().isEmpty(), "B's card reached an agent granted only A: " + toolNames(result));
        assertTrue(result.executors().isEmpty());
        assertTrue(peer.received.isEmpty(), "B's credential was sent for an agent whose grant was checked for A: " + peer.received);
        assertNull(manager.cachedCard(peer.cardKey("A")), "B's card is never cached under A's binding");
        assertNull(manager.cachedCard(peer.cardKey("B")));
        verify(connectionResolver).resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), eq("A"));

        // Bound to A throughout: A's own card is fetched with A's credential.
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn("A");
        bindingNow.set("A");

        var again = manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"));

        assertEquals(List.of("peer_a_skill"), toolNames(again));
        assertEquals(List.of("Bearer token-a"), peer.received, "A's card was fetched with A's credential, and only then");
    }

    @Test
    @DisplayName("a card fetched after a rebind without an eviction is neither cached nor handed out on that turn (#1179)")
    void cardFetchedAfterARebindIsNeitherCachedNorHandedOut() {
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        // Checked for A; the registry entry expired and reloaded bound to B before
        // the fetch, with no eviction. The re-check is on B, which this agent holds,
        // but the revisions of B's secrets when its request was sent were never read:
        // a read taken after the request would label it with whatever B has now.
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn("A", "A", "B");
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenReturn(bound("token-b", "B"));

        var result = manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-b"));

        assertTrue(result.toolSpecs().isEmpty(), toolNames(result).toString());
        assertNull(manager.cachedCard(peer.cardKey("A")), "B's card under A's key would be served to the next A-granted agent");
        assertNull(manager.cachedCard(peer.cardKey("B")), "B's card is not labelled with a revision read after its request");

        // A discovery that checks B and fetches with B hands B's card out.
        assertEquals(List.of("peer_b_skill"), toolNames(manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-b"))));

        // The next discovery, bound to A, misses the cache and fetches A's card.
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn("A");
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenReturn(bound("token-a", "A"));

        var next = manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"));

        assertEquals(List.of("peer_a_skill"), toolNames(next));
        assertEquals(3, peer.received.size(), "a fetch, not a cache hit on B's card");
    }

    @Test
    @DisplayName("a card fetched with a binding the asking agent is not granted is refused, though its first check passed (#1179)")
    void cardFetchedWithAnUngrantedBindingIsRefused() {
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        // Both reads of the initial check see A; only the check after the fetch
        // refuses.
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn("A", "A")
                .thenThrow(new ConnectionException(ConnectionException.Reason.SECRET_NOT_GRANTED, "B's secret is not granted to agent-a"));
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenReturn(bound("token-b", "B"));

        var result = manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"));

        assertTrue(result.toolSpecs().isEmpty(), toolNames(result).toString());
        assertTrue(result.executors().isEmpty());
        assertNull(manager.cachedCard(peer.cardKey("A")));
        assertEquals(1, peer.received.size(), "the card was fetched with B's credential before the refusal, once");
    }

    @Test
    @DisplayName("control: a fetch that carried the binding checked keeps its tools; a cache hit is not checked a third time")
    void unchangedBindingIsCheckedAroundItsRevisionRead() {
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn("A");
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenReturn(bound("token-a", "A"));

        assertEquals(List.of("peer_a_skill"), toolNames(manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"))));
        assertEquals(List.of("peer_a_skill"), toolNames(manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"))));

        // Twice per discovery, on both sides of the revision read; the first, a network
        // fetch, checks again after it (twice more), the second's cache hit does not.
        verify(connectionResolver, times(6)).requireGrantedBinding(eq(CONNECTION), any());
        assertEquals(1, peer.received.size(), "the second discovery is served from the cache under A's binding");
    }

    /**
     * A binding whose credential is one vault secret, as a static connection's
     * fingerprint names it.
     */
    private static final String VAULT_BINDING = "STATIC|SERVICE|Bearer ${vault:peer-key}";

    @Test
    @DisplayName("a card fetched with one revision of the secret is fetched again once the secret has another, though its reference is the same")
    void cardOfAnEarlierRevisionIsFetchedAgain() {
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn(VAULT_BINDING);
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenReturn(bound("token-a", VAULT_BINDING),
                bound("token-b", VAULT_BINDING));
        when(secretResolver.grantRevision("${vault:peer-key}")).thenReturn("r1");
        assertEquals(List.of("peer_a_skill"), toolNames(manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"))));

        // Replaced on another node and granted to agent B; this node missed the value's
        // invalidation and then saw a grant-only one, so the grant it reads is r2's.
        when(secretResolver.grantRevision("${vault:peer-key}")).thenReturn("r2");
        var forB = manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-b"));

        assertEquals(List.of("peer_b_skill"), toolNames(forB), "the card fetched with r1 is not handed to an agent checked against r2");
        assertEquals(List.of("Bearer token-a", "Bearer token-b"), peer.received);
    }

    @Test
    @DisplayName("a grant revoked while the card is fetched, the binding and revision unchanged: its tools are not handed out (#1179)")
    void grantRevokedDuringTheFetchHandsOutNothing() {
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        var agentA = SecretAccess.agent("agent-a");
        var fetched = new AtomicBoolean();
        // A grant-only edit: the binding and the revision stay as they were, so nothing
        // a cache compares changes. agent-a is admitted until the card has been
        // fetched.
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenAnswer(inv -> {
            if (fetched.get() && inv.getArgument(1) == agentA) {
                throw new ConnectionException(ConnectionException.Reason.SECRET_NOT_GRANTED, "revoked for agent-a");
            }
            return VAULT_BINDING;
        });
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenAnswer(inv -> {
            fetched.set(true);
            return bound("token-a", VAULT_BINDING);
        });
        when(secretResolver.grantRevision("${vault:peer-key}")).thenReturn("r1");

        var result = manager.discoverTools(List.of(peer.config()), agentA);

        assertTrue(result.toolSpecs().isEmpty(), "the revoked agent got the card's tools: " + toolNames(result));
        assertTrue(result.executors().isEmpty());
        // The card itself was fetched under a binding and revision the check read: an
        // agent that still holds the grant is served it from the cache.
        assertEquals(List.of("peer_a_skill"), toolNames(manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-b"))));
        assertEquals(1, peer.received.size());
    }

    @Test
    @DisplayName("two agents the same stub admits share the cached card while the secret's revision is unchanged")
    void admittedAgentsShareTheCardWhileTheRevisionIsUnchanged() {
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn(VAULT_BINDING);
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenReturn(bound("token-a", VAULT_BINDING));
        when(secretResolver.grantRevision("${vault:peer-key}")).thenReturn("r1");

        manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"));
        var forB = manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-b"));

        assertEquals(List.of("peer_a_skill"), toolNames(forB));
        assertEquals(1, peer.received.size(), "served from the cache: the revision did not change");
    }

    @Test
    @DisplayName("a card whose secret changed revision while it was fetched is neither cached nor handed out on that turn")
    void cardFetchedAcrossARevisionChangeIsNotCached() {
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn(VAULT_BINDING);
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenReturn(bound("token-a", VAULT_BINDING));
        // Read on both sides of the grant check, then after the fetch.
        when(secretResolver.grantRevision("${vault:peer-key}")).thenReturn("r1", "r1", "r2");

        assertEquals(List.of(), toolNames(manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"))),
                "the revision the card came from is unknown, so no grant check covers it");
        assertNull(manager.cachedCard(peer.cardKey(VAULT_BINDING)), "the refused card is not cached either");
        assertEquals(List.of("peer_a_skill"), toolNames(manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"))));

        assertEquals(2, peer.received.size(), "nothing was cached under a revision the fetch may not have used");
    }

    @Test
    @DisplayName("a revision that cannot be read matches no cached card, and hands out no tools")
    void unreadableRevisionIsAMiss() {
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn(VAULT_BINDING);
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenReturn(bound("token-a", VAULT_BINDING));
        when(secretResolver.grantRevision("${vault:peer-key}")).thenReturn("r1");
        manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"));

        when(secretResolver.grantRevision("${vault:peer-key}"))
                .thenThrow(new SecretResolver.CredentialBindingUnavailableException("vault down", new IllegalStateException()));
        var result = manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"));

        assertTrue(result.toolSpecs().isEmpty(), "no revision the grant check read, so no card matches it");
        assertEquals(1, peer.received.size(), "nothing is fetched for a check that is not bound to a revision");
    }

    @Test
    @DisplayName("a secret replaced right after the grant check: the new revision's card is not handed to an agent checked under the old one")
    void secretReplacedBetweenTheGrantCheckAndTheRevisionRead() {
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        var agentA = SecretAccess.agent("agent-a");
        var revision = new AtomicReference<>("r1");
        when(secretResolver.grantRevision("${vault:peer-key}")).thenAnswer(inv -> revision.get());
        // r1 is granted to agent-a; r2, which replaces it on another node right after
        // this node's first check read r1, is granted to agent-b only.
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenAnswer(inv -> {
            if ("r2".equals(revision.get()) && inv.getArgument(1) == agentA) {
                throw new ConnectionException(ConnectionException.Reason.SECRET_NOT_GRANTED, "r2 is granted to agent-b only");
            }
            revision.set("r2");
            return VAULT_BINDING;
        });
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenReturn(bound("token-b", VAULT_BINDING));

        var result = manager.discoverTools(List.of(peer.config()), agentA);

        assertTrue(result.toolSpecs().isEmpty(), "r2's card reached an agent whose grant was checked under r1: " + toolNames(result));
        assertTrue(peer.received.isEmpty(), "r2's credential was sent for an agent r2 does not admit");
        assertNull(manager.cachedCard(peer.cardKey(VAULT_BINDING)));
    }

    @Test
    @DisplayName("warn mode: a revision that cannot be read withholds nothing, as the grant itself refuses nothing")
    void warnModeDoesNotWithholdOnAnUnreadableRevision() {
        when(secretResolver.grantEnforcement()).thenReturn(VaultGrantGate.Mode.WARN);
        var peer = new BindingAwarePeer();
        var manager = peer.manager();
        when(connectionResolver.requireGrantedBinding(eq(CONNECTION), any())).thenReturn(VAULT_BINDING);
        when(connectionResolver.resolveBoundForDiscovery(eq(CONNECTION), any(URI.class), any(), any())).thenReturn(bound("token-a", VAULT_BINDING));
        when(secretResolver.grantRevision("${vault:peer-key}"))
                .thenThrow(new SecretResolver.CredentialBindingUnavailableException("vault down", new IllegalStateException()));

        assertEquals(List.of("peer_a_skill"), toolNames(manager.discoverTools(List.of(peer.config()), SecretAccess.agent("agent-a"))));
        assertNull(manager.cachedCard(peer.cardKey(VAULT_BINDING)), "an unknown revision still caches nothing");
    }

    @Test
    @DisplayName("a real secret resolver: a secret replaced on another node is sent on a cache miss, and its card is not handed to the old revision's agent")
    void replacedSecretReadOnACacheMissIsNotHandedToTheOldRevisionsAgent() throws Exception {
        var ref = new SecretReference("default", "peer-key");
        ISecretProvider provider = mock(ISecretProvider.class);
        SingleRecordReads.composedFrom(provider);
        when(provider.isAvailable()).thenReturn(true);
        when(provider.getMetadata(ref))
                .thenReturn(new SecretMetadata("default", "peer-key", Instant.now(), null, null, "r1", null, List.of("agent-a")));
        var secrets = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100, "enforce");
        secrets.init();
        var agentA = SecretAccess.agent("agent-a");
        // This node caches r1's grant (granted to agent-a) and holds no value.
        secrets.requireGranted(List.of("${vault:peer-key}"), agentA, "test");
        // Replaced on another node and granted to agent-b only; the invalidation never
        // reaches this node.
        when(provider.getMetadata(ref))
                .thenReturn(new SecretMetadata("default", "peer-key", Instant.now(), null, null, "r2", null, List.of("agent-b")));
        when(provider.resolve(ref)).thenReturn("token-b");
        var received = new CopyOnWriteArrayList<String>();
        OutboundEngine engine = hop -> {
            List<String> values = hop.headers().get("Authorization");
            received.add(values == null || values.isEmpty() ? null : values.getFirst());
            byte[] card = "{\"name\":\"peer\",\"skills\":[{\"id\":\"b_skill\",\"description\":\"b\"}]}".getBytes(StandardCharsets.UTF_8);
            return new OutboundEngine.Received(200, null, Map.of(), new ByteArrayInputStream(card));
        };
        var manager = new A2AToolProviderManager(globalVariableResolver, secrets, false, A2AToolProviderManager.DEFAULT_MAX_DESCRIPTION_CHARS,
                A2AToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES, A2AToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES_PER_AGENT, connectionResolver,
                TestOutbound.facade(engine));

        var result = manager.discoverTools(List.of(config("${vault:peer-key}")), agentA);

        assertEquals(List.of("Bearer token-b"), received, "the card fetch, outside agent grants, read the new value on its miss");
        assertTrue(result.toolSpecs().isEmpty(), "r2's card reached an agent whose grant was checked under r1: " + toolNames(result));
        assertNull(manager.cachedCard(A2AToolProviderManager.cardCacheKey(AGENT_URL, "${vault:peer-key}")));
    }

    @Test
    @DisplayName("the card cache is bounded: expired cards go first, then the oldest, so rotated credential values do not accumulate")
    void cardCacheIsBounded() {
        var manager = new A2AToolProviderManager(globalVariableResolver, secretResolver, false, connectionResolver);
        long now = System.currentTimeMillis();
        long generation = manager.cardGeneration();
        // Expired cards of superseded credential values, never read again.
        for (int i = 0; i < 40; i++) {
            manager.publishCard("http://stale/" + i, new A2AToolProviderManager.CachedAgentInfo(Map.of(), now - 400_000), generation);
        }
        for (int i = 0; i < A2AToolProviderManager.MAX_CACHED_CARDS + 20; i++) {
            manager.publishCard("http://fresh/" + i, new A2AToolProviderManager.CachedAgentInfo(Map.of(), now + i), generation);
        }

        assertEquals(A2AToolProviderManager.MAX_CACHED_CARDS, manager.getActiveConnectionCount(), "the cache outgrew its bound");
        assertNull(manager.cachedCard("http://stale/0"), "an expired card was kept");
        assertNotNull(manager.cachedCard("http://fresh/" + (A2AToolProviderManager.MAX_CACHED_CARDS + 19)), "the newest card must survive");
        assertNull(manager.cachedCard("http://fresh/0"), "the oldest fresh card is the one dropped");
    }

    @Test
    @DisplayName("eviction removes only the card it selected: one a concurrent discovery replaced meanwhile is kept")
    void evictionKeepsAReplacedCard() {
        var cache = new ConcurrentHashMap<String, A2AToolProviderManager.CachedAgentInfo>();
        var old = new A2AToolProviderManager.CachedAgentInfo(Map.of(), 1L);
        var other = new A2AToolProviderManager.CachedAgentInfo(Map.of(), 2L);
        cache.put("http://peer/a", old);
        cache.put("http://peer/b", other);
        var selected = List.of(Map.entry("http://peer/a", old), Map.entry("http://peer/b", other));
        var fresh = new A2AToolProviderManager.CachedAgentInfo(Map.of(), 3L);
        cache.put("http://peer/a", fresh); // replaced after the selection

        A2AToolProviderManager.removeUnchanged(cache, selected);

        assertEquals(fresh, cache.get("http://peer/a"), "the fresh card was removed with the old one");
        assertNull(cache.get("http://peer/b"), "a card still as selected is removed");
    }

    private static ConnectionResolver.DiscoveryCredential bound(String token, String fingerprint) {
        return new ConnectionResolver.DiscoveryCredential(Optional.of(new ResolvedCredential("Authorization", "Bearer " + token)),
                fingerprint);
    }

    private static List<String> toolNames(A2AToolProviderManager.A2AToolsResult result) {
        return result.toolSpecs().stream().map(ToolSpecification::name).toList();
    }

    /**
     * A peer, answered from memory through a real {@code OutboundHttp} facade (no
     * socket), whose agent card lists a skill named after the token it was fetched
     * with: {@code a_skill} for {@code token-a}, {@code b_skill} for
     * {@code token-b}.
     */
    private final class BindingAwarePeer {

        private final List<String> received = new CopyOnWriteArrayList<>();

        private final OutboundEngine engine = hop -> {
            List<String> values = hop.headers().get("Authorization");
            String authorization = values == null || values.isEmpty() ? null : values.getFirst();
            received.add(authorization);
            if (!"Bearer token-a".equals(authorization) && !"Bearer token-b".equals(authorization)) {
                // A request that carries neither expected credential is refused, so a
                // regression that stops
                // sending the Authorization header fails its test rather than getting a card.
                return new OutboundEngine.Received(401, null, Map.of(), new ByteArrayInputStream(new byte[0]));
            }
            String skill = "Bearer token-b".equals(authorization) ? "b_skill" : "a_skill";
            byte[] card = ("{\"name\":\"peer\",\"skills\":[{\"id\":\"" + skill + "\",\"description\":\"" + skill + "\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            return new OutboundEngine.Received(200, null, Map.of(), new ByteArrayInputStream(card));
        };

        A2AToolProviderManager manager() {
            return new A2AToolProviderManager(globalVariableResolver, secretResolver, false, A2AToolProviderManager.DEFAULT_MAX_DESCRIPTION_CHARS,
                    A2AToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES, A2AToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES_PER_AGENT, connectionResolver,
                    TestOutbound.facade(engine));
        }

        A2AAgentConfig config() {
            return A2ACredentialTest.config(CONNECTION);
        }

        String cardKey(String fingerprint) {
            return A2AToolProviderManager.cardCacheKey(AGENT_URL, CONNECTION + "|" + fingerprint);
        }
    }

    private static ConnectionConfiguration staticConnection(String valueTemplate) {
        var auth = new StaticAuth();
        auth.setValueTemplate(valueTemplate);
        var connection = new ConnectionConfiguration();
        connection.setName("peer");
        connection.setStaticAuth(auth);
        return connection;
    }
}
