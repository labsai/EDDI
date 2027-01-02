/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import ai.labs.eddi.engine.security.SelfUrlResolver;
import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import ai.labs.eddi.secrets.SecretResolver;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClients;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link EmbeddingModelFactory} and {@link EmbeddingStoreFactory} hold every
 * endpoint and host they are given to the {@link OutboundTargetPolicy}: with
 * {@code eddi.security.ssrf-protection.enabled} a private address is refused
 * before any client is built — before pgvector would connect and
 * {@code CREATE TABLE} there, before a MongoDB client dials EDDI's own database
 * — and with it off only the metadata service is, as before.
 * <p>
 * No DNS: {@code store.corp.example} resolves to a private address,
 * {@code vectors.example.com} to a public one.
 */
@DisplayName("embedding factories honour the outbound target policy")
class EmbeddingFactoriesTargetPolicyTest {

    private static final String PRIVATE_HOST = "store.corp.example";
    private static final String PUBLIC_HOST = "vectors.example.com";

    private static final UrlValidationUtils.HostResolver RESOLVER = host -> switch (host) {
        case PRIVATE_HOST -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{10, 0, 0, 7})};
        case PUBLIC_HOST -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{93, (byte) 184, (byte) 216, 34})};
        default -> {
            // An IP literal is its own address (no lookup is made for one); any other
            // name is unknown here.
            if (!host.matches("[0-9A-Fa-f:.]+")) {
                throw new UnknownHostException(host);
            }
            yield new InetAddress[]{InetAddress.getByName(host)};
        }
    };

    private static final OutboundTargetPolicy ON = new OutboundTargetPolicy(true, new SelfUrlResolver(Optional.of("http://127.0.0.1:7070"), 7070),
            RESOLVER);
    private static final OutboundTargetPolicy OFF = new OutboundTargetPolicy(false, null, RESOLVER);

    private GlobalVariableResolver gvr;
    private SecretResolver sr;

    @BeforeEach
    void setUp() {
        gvr = mock(GlobalVariableResolver.class);
        sr = mock(SecretResolver.class);
        when(gvr.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        when(sr.resolveSecrets(any(), any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private static RagConfiguration model(String provider, Map<String, String> params) {
        var config = new RagConfiguration();
        config.setEmbeddingProvider(provider);
        config.setEmbeddingParameters(params);
        return config;
    }

    private static RagConfiguration store(String type, Map<String, String> params) {
        var config = new RagConfiguration();
        config.setStoreNamespace("id");
        config.setStoreType(type);
        config.setStoreParameters(params);
        return config;
    }

    @Nested
    @DisplayName("EmbeddingModelFactory")
    class Models {

        @Test
        @DisplayName("protection on: a private baseUrl is refused for openai, mistral, ollama and gemini, an endpoint for azure and vertex")
        void onRefusesPrivate() {
            var factory = new EmbeddingModelFactory(gvr, sr, ON);
            String privateUrl = "http://" + PRIVATE_HOST + ":11434";
            for (String provider : new String[]{"openai", "mistral", "ollama", "gemini"}) {
                var e = assertThrows(IllegalArgumentException.class,
                        () -> factory.getOrCreate(model(provider, Map.of("apiKey", "k", "baseUrl", privateUrl)), EmbeddingInputType.DOCUMENT,
                                SecretAccess.outsideAgentGrants("test")),
                        provider);
                assertTrue(e.getMessage().contains("private/internal"), provider + ": " + e.getMessage());
            }
            assertThrows(IllegalArgumentException.class, () -> factory.getOrCreate(
                    model("azure-openai", Map.of("apiKey", "k", "endpoint", privateUrl)), EmbeddingInputType.DOCUMENT,
                    SecretAccess.outsideAgentGrants("test")));
            assertThrows(IllegalArgumentException.class, () -> factory.getOrCreate(
                    model("vertex", Map.of("project", "p", "endpoint", PRIVATE_HOST + ":443")), EmbeddingInputType.DOCUMENT,
                    SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("protection on: ollama's default baseUrl is localhost, so it is refused too — the operator must name a public endpoint")
        void onRefusesOllamaDefault() {
            var factory = new EmbeddingModelFactory(gvr, sr, ON);
            assertThrows(IllegalArgumentException.class,
                    () -> factory.getOrCreate(model("ollama", Map.of()), EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("protection on: a public endpoint and this deployment's own origin pass")
        void onAllowsPublicAndSelf() {
            var factory = new EmbeddingModelFactory(gvr, sr, ON);
            assertNotNull(factory.getOrCreate(model("openai", Map.of("apiKey", "k", "baseUrl", "https://" + PUBLIC_HOST + "/v1")),
                    EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")));
            assertNotNull(factory.getOrCreate(model("ollama", Map.of("baseUrl", "http://127.0.0.1:7070")), EmbeddingInputType.DOCUMENT,
                    SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("protection off (and the two-argument constructor): a private endpoint builds, the metadata service does not")
        void offAllowsPrivate() {
            var factory = new EmbeddingModelFactory(gvr, sr, OFF);
            assertNotNull(factory.getOrCreate(model("openai", Map.of("apiKey", "k", "baseUrl", "http://" + PRIVATE_HOST + "/v1")),
                    EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")));
            var legacy = new EmbeddingModelFactory(gvr, sr);
            assertNotNull(legacy.getOrCreate(model("ollama", Map.of("baseUrl", "http://" + PRIVATE_HOST + ":11434")), EmbeddingInputType.DOCUMENT,
                    SecretAccess.outsideAgentGrants("test")));
            var e = assertThrows(IllegalArgumentException.class,
                    () -> legacy.getOrCreate(model("ollama", Map.of("baseUrl", "http://169.254.169.254")), EmbeddingInputType.DOCUMENT,
                            SecretAccess.outsideAgentGrants("test")));
            assertTrue(e.getMessage().contains("instance-metadata"), e.getMessage());
        }
    }

    @Test
    @DisplayName("an Azure or Vertex endpoint whose host the SDK would read differently is refused")
    void sdkEndpointsAreTheCheckedOnes() {
        var factory = new EmbeddingModelFactory(gvr, sr, OFF);
        for (String rest : new String[]{"8.8.8.8#x.attacker.test", "8.8.8.8?x.attacker.test", "x.attacker.test@8.8.8.8"}) {
            assertThrows(IllegalArgumentException.class, () -> factory.getOrCreate(
                    model("azure-openai", Map.of("apiKey", "k", "endpoint", "https://" + rest)), EmbeddingInputType.DOCUMENT,
                    SecretAccess.outsideAgentGrants("test")), rest);
            var vertex = assertThrows(IllegalArgumentException.class, () -> factory.getOrCreate(
                    model("vertex", Map.of("project", "p", "endpoint", rest)), EmbeddingInputType.DOCUMENT,
                    SecretAccess.outsideAgentGrants("test")), rest);
            assertTrue(vertex.getMessage().contains("must hold only"), vertex.getMessage());
        }
    }

    @Nested
    @DisplayName("EmbeddingStoreFactory")
    class Stores {

        @Test
        @DisplayName("protection on: a private pgvector host is refused before any connection or CREATE TABLE")
        void onRefusesPgvector() {
            var factory = new EmbeddingStoreFactory(gvr, sr, ON);
            var e = assertThrows(IllegalArgumentException.class,
                    () -> factory.getOrCreate("kb-pg", store("pgvector", Map.of("host", PRIVATE_HOST, "password", "pw")),
                            SecretAccess.outsideAgentGrants("test")));
            assertTrue(e.getMessage().startsWith("pgvector storeParameters.host refused"), e.getMessage());
            assertTrue(e.getMessage().contains("private/internal"), e.getMessage());
            assertThrows(IllegalArgumentException.class,
                    () -> factory.getOrCreate("kb-pg2", store("pgvector", Map.of("host", "10.0.0.9", "password", "pw")),
                            SecretAccess.outsideAgentGrants("test")));
            assertThrows(IllegalArgumentException.class,
                    () -> factory.getOrCreate("kb-pg3", store("pgvector", Map.of("password", "pw")), SecretAccess.outsideAgentGrants("test")),
                    "the default host is localhost");
        }

        @Test
        @DisplayName("protection on: every host in a MongoDB connection string is checked — EDDI's own database is private")
        void onRefusesMongoHosts() {
            var factory = new EmbeddingStoreFactory(gvr, sr, ON);
            var e = assertThrows(IllegalArgumentException.class, () -> factory.getOrCreate("kb-mongo",
                    store("mongodb-atlas", Map.of("connectionString", "mongodb://" + PUBLIC_HOST + ":27017," + PRIVATE_HOST + ":27017/eddi")),
                    SecretAccess.outsideAgentGrants("test")));
            assertTrue(e.getMessage().startsWith("mongodb-atlas storeParameters.host refused"), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> factory.getOrCreate("kb-mongo2",
                    store("mongodb-atlas", Map.of("connectionString", "mongodb://127.0.0.1:27017/eddi")), SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("protection on: private Qdrant, Elasticsearch and Chroma addresses are refused")
        void onRefusesOtherStores() {
            var factory = new EmbeddingStoreFactory(gvr, sr, ON);
            var qdrant = assertThrows(IllegalArgumentException.class,
                    () -> factory.getOrCreate("kb-q", store("qdrant", Map.of("host", PRIVATE_HOST)), SecretAccess.outsideAgentGrants("test")));
            assertTrue(qdrant.getMessage().startsWith("qdrant storeParameters.host refused"), qdrant.getMessage());
            assertThrows(IllegalArgumentException.class,
                    () -> factory.getOrCreate("kb-es", store("elasticsearch", Map.of("serverUrl", "http://" + PRIVATE_HOST + ":9200")),
                            SecretAccess.outsideAgentGrants("test")));
            assertThrows(IllegalArgumentException.class,
                    () -> factory.getOrCreate("kb-es2", store("elasticsearch", Map.of()), SecretAccess.outsideAgentGrants("test")),
                    "the default serverUrl is localhost");
            assertThrows(IllegalArgumentException.class,
                    () -> factory.getOrCreate("kb-ch", store("chroma", Map.of("baseUrl", "http://" + PRIVATE_HOST + ":8000")),
                            SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("protection on: a public Elasticsearch URL builds")
        void onAllowsPublic() {
            var factory = new EmbeddingStoreFactory(gvr, sr, ON);
            assertNotNull(factory.getOrCreate("kb-es-pub", store("elasticsearch", Map.of("serverUrl", "https://" + PUBLIC_HOST + ":9200")),
                    SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("protection on: an IPv6 host is judged as the address that is dialled, IPv4-mapped forms included")
        void onJudgesIpv6HostsAsDialled() {
            var factory = new EmbeddingStoreFactory(gvr, sr, ON);
            for (String host : new String[]{"::ffff:7f00:1", "::ffff:a9fe:a9fe", "::1", "[::1]", "fd00::5", "127.0.0.1"}) {
                var pg = assertThrows(IllegalArgumentException.class,
                        () -> factory.getOrCreate("kb-pg-v6", store("pgvector", Map.of("host", host, "password", "pw")),
                                SecretAccess.outsideAgentGrants("test")),
                        host);
                assertTrue(pg.getMessage().startsWith("pgvector storeParameters.host refused"), host + ": " + pg.getMessage());
                var qdrant = assertThrows(IllegalArgumentException.class,
                        () -> factory.getOrCreate("kb-q-v6", store("qdrant", Map.of("host", host)), SecretAccess.outsideAgentGrants("test")),
                        host);
                assertTrue(qdrant.getMessage().startsWith("qdrant storeParameters.host refused"), host + ": " + qdrant.getMessage());
            }
            // Controls: public literals pass, so the refusals above are about the address.
            assertNotNull(factory.getOrCreate("kb-q-public6", store("qdrant", Map.of("host", "2001:4860:4860::8888")),
                    SecretAccess.outsideAgentGrants("test")));
            assertNotNull(factory.getOrCreate("kb-q-public4", store("qdrant", Map.of("host", "93.184.216.34")),
                    SecretAccess.outsideAgentGrants("test")));
            var proxy = assertThrows(IllegalArgumentException.class, () -> factory.getOrCreate("kb-mongo-v6", store("mongodb-atlas",
                    Map.of("connectionString", "mongodb://" + PUBLIC_HOST + ":27017/eddi?proxyHost=::ffff:7f00:1&proxyPort=1080")),
                    SecretAccess.outsideAgentGrants("test")));
            assertTrue(proxy.getMessage().startsWith("mongodb-atlas storeParameters.host refused"), proxy.getMessage());
        }

        @Test
        @DisplayName("protection off: the metadata service is refused in its IPv6 and IPv4-mapped forms too")
        void offRefusesIpv6MetadataForms() {
            var factory = new EmbeddingStoreFactory(gvr, sr, OFF);
            for (String host : new String[]{"::ffff:a9fe:a9fe", "fd00:ec2::254", "fd00:ec2::23", "fd20:ce::254", "fd00:c1::a9fe:a9fe",
                    "fd00:42::42"}) {
                var e = assertThrows(IllegalArgumentException.class,
                        () -> factory.getOrCreate("kb-q-meta6", store("qdrant", Map.of("host", host)), SecretAccess.outsideAgentGrants("test")),
                        host);
                assertTrue(e.getMessage().startsWith("qdrant storeParameters.host refused"), host + ": " + e.getMessage());
                assertTrue(e.getMessage().contains("instance-metadata"), host + ": " + e.getMessage());
            }
        }

        @Test
        @DisplayName("protection off: a MongoDB proxyHost that a URL parser would cut short is refused, not judged by its first part")
        void mongoProxyHostIsJudgedWhole() {
            var factory = new EmbeddingStoreFactory(gvr, sr, OFF);
            var e = assertThrows(IllegalArgumentException.class, () -> factory.getOrCreate("kb-mongo-cut", store("mongodb-atlas",
                    Map.of("connectionString", "mongodb://" + PUBLIC_HOST + ":27017/eddi?proxyHost=8.8.8.8%3Fx.attacker.test&proxyPort=1080")),
                    SecretAccess.outsideAgentGrants("test")));
            assertTrue(e.getMessage().startsWith("mongodb-atlas storeParameters.host refused"), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> OFF.resolveValidatedHost("8.8.8.8#x.attacker.test"));
            for (String proxyHost : new String[]{"[2001:4860:4860::8888]x.attacker.test", "%20" + PUBLIC_HOST}) {
                for (var policy : new OutboundTargetPolicy[]{ON, OFF}) {
                    assertThrows(IllegalArgumentException.class, () -> new EmbeddingStoreFactory(gvr, sr, policy).getOrCreate("kb-mongo-cut2",
                            store("mongodb-atlas", Map.of("connectionString",
                                    "mongodb://" + PUBLIC_HOST + ":27017/eddi?proxyHost=" + proxyHost + "&proxyPort=1080")),
                            SecretAccess.outsideAgentGrants("test")), proxyHost);
                }
            }
        }

        @Test
        @DisplayName("an Elasticsearch URL whose host Elastic's client would read differently is refused")
        void elasticsearchHostIsTheCheckedOne() {
            for (var policy : new OutboundTargetPolicy[]{ON, OFF}) {
                var factory = new EmbeddingStoreFactory(gvr, sr, policy);
                for (String url : new String[]{"http://8.8.8.8?x.attacker.test:9200", "http://8.8.8.8#x.attacker.test:9200",
                        "http://x.attacker.test@8.8.8.8:9200", "http://8.8.8.8:9200/x"}) {
                    assertThrows(IllegalArgumentException.class,
                            () -> factory.getOrCreate("kb-es-cut", store("elasticsearch", Map.of("serverUrl", url)),
                                    SecretAccess.outsideAgentGrants("test")),
                            url);
                }
            }
        }

        @Test
        @DisplayName("a host the MongoDB driver finds by itself (an SRV target, a replica-set member) is checked as it is resolved")
        void mongoHostsFoundByTheDriverAreChecked() throws Exception {
            var on = new EmbeddingStoreFactory(gvr, sr, ON);
            for (String host : new String[]{"10.0.0.5", PRIVATE_HOST, "127.0.0.1", "::1", "169.254.169.254"}) {
                var refused = assertThrows(UnknownHostException.class, () -> on.resolveCheckedMongoHost(host, List.of()), host);
                assertTrue(refused.getMessage().startsWith("mongodb-atlas host refused"), refused.getMessage());
            }

            assertEquals("93.184.216.34", on.resolveCheckedMongoHost("93.184.216.34", List.of()).get(0).getHostAddress());

            var off = new EmbeddingStoreFactory(gvr, sr, OFF);
            assertEquals("10.0.0.5", off.resolveCheckedMongoHost("10.0.0.5", List.of()).get(0).getHostAddress());
            assertThrows(UnknownHostException.class, () -> off.resolveCheckedMongoHost("169.254.169.254", List.of()));
            assertThrows(UnknownHostException.class, () -> off.resolveCheckedMongoHost("::ffff:a9fe:a9fe", List.of()));
        }

        @Test
        @DisplayName("the MongoDB driver is handed exactly the addresses that were judged, and one bad address among several refuses the name")
        void mongoHostIsResolvedOnceAndEveryAddressIsJudged() throws Exception {
            var lookups = new AtomicInteger();
            InetAddress publicOne = InetAddress.getByAddress("multi.example", new byte[]{93, (byte) 184, (byte) 216, 34});
            InetAddress publicTwo = InetAddress.getByAddress("multi.example", new byte[]{93, (byte) 184, (byte) 216, 35});
            InetAddress privateOne = InetAddress.getByAddress("multi.example", new byte[]{10, 0, 0, 7});
            InetAddress metadata = InetAddress.getByAddress("multi.example", new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254});
            InetAddress[][] answer = {{publicOne, publicTwo}};
            UrlValidationUtils.HostResolver resolver = host -> {
                lookups.incrementAndGet();
                return answer[0];
            };
            var on = new EmbeddingStoreFactory(gvr, sr, new OutboundTargetPolicy(true, null, resolver));

            assertEquals(List.of(publicOne, publicTwo), on.resolveCheckedMongoHost("multi.example", List.of()));
            assertEquals(1, lookups.get(), "one lookup: what is judged is what is returned");

            answer[0] = new InetAddress[]{publicOne, privateOne};
            assertThrows(UnknownHostException.class, () -> on.resolveCheckedMongoHost("multi.example", List.of()));

            var off = new EmbeddingStoreFactory(gvr, sr, new OutboundTargetPolicy(false, null, resolver));
            assertEquals(List.of(publicOne, privateOne), off.resolveCheckedMongoHost("multi.example", List.of()));
            answer[0] = new InetAddress[]{publicOne, metadata};
            assertThrows(UnknownHostException.class, () -> off.resolveCheckedMongoHost("multi.example", List.of()));
        }

        private static final UrlValidationUtils.HostResolver INTERNAL = host -> new InetAddress[]{InetAddress.getByAddress(host,
                new byte[]{10, 0, 0, 7})};

        @Test
        @DisplayName("an allowance for one port of a host admits that port when the driver connects, and no other port of it")
        void portAllowanceCoversItsPortOnly() throws Exception {
            var factory = new EmbeddingStoreFactory(gvr, sr, new OutboundTargetPolicy(true, null, INTERNAL, Set.of("db.internal:27018")));

            assertEquals(1, factory.resolveCheckedMongoHost("db.internal", List.of(27018)).size());
            assertThrows(UnknownHostException.class, () -> factory.resolveCheckedMongoHost("db.internal", List.of(27017)));
            assertThrows(UnknownHostException.class, () -> factory.resolveCheckedMongoHost("db.internal", List.of(27018, 27017)));
            assertThrows(UnknownHostException.class, () -> factory.resolveCheckedMongoHost("db.internal", List.of()));
        }

        @Test
        @DisplayName("several ports of one host are judged by one lookup, whose answer is the one returned")
        void severalPortsOneLookup() throws Exception {
            var lookups = new AtomicInteger();
            UrlValidationUtils.HostResolver rotating = host -> new InetAddress[]{
                    InetAddress.getByAddress(host, new byte[]{93, (byte) 184, (byte) 216, (byte) lookups.incrementAndGet()})};
            var factory = new EmbeddingStoreFactory(gvr, sr, new OutboundTargetPolicy(true, null, rotating));

            var addresses = factory.resolveCheckedMongoHost("db.example.com", List.of(27017, 27018));

            assertEquals(1, lookups.get());
            assertEquals(List.of("93.184.216.1"), addresses.stream().map(InetAddress::getHostAddress).toList());
        }

        @Test
        @DisplayName("the driver announces a server's port before it asks for the host's address")
        void driverAnnouncesThePortFirst() throws Exception {
            var factory = new EmbeddingStoreFactory(gvr, sr, new OutboundTargetPolicy(true, null, INTERNAL, Set.of("db.internal:27018")));
            var answered = new LinkedBlockingQueue<String>();
            var check = factory.new MongoDialCheck();
            var settings = MongoClientSettings.builder().applyConnectionString(new ConnectionString("mongodb://db.internal:27018/eddi"))
                    .applyToConnectionPoolSettings(pool -> pool.addConnectionPoolListener(check)).inetAddressResolver(host -> {
                        try {
                            answered.add(check.lookupByName(host).get(0).getHostAddress());
                        } catch (UnknownHostException e) {
                            answered.add("refused");
                        }
                        // Nothing is dialled by this test.
                        throw new UnknownHostException(host);
                    }).build();

            try (var client = MongoClients.create(settings)) {
                assertNotNull(client);
                assertEquals("10.0.0.7", answered.poll(20, TimeUnit.SECONDS));
            }
        }

        @Test
        @DisplayName("a host and a port are joined so that an IPv6 literal keeps its brackets")
        void hostAndPortBracketsIpv6() {
            assertEquals("[::1]:5432", EmbeddingStoreFactory.hostAndPort("::1", 5432));
            assertEquals("[::1]:5432", EmbeddingStoreFactory.hostAndPort("[::1]", "5432"));
            assertEquals("[fd00::5]", EmbeddingStoreFactory.hostAndPort("fd00::5", null));
            assertEquals("db.example:5432", EmbeddingStoreFactory.hostAndPort("db.example", 5432));
            assertEquals("10.0.0.5:6334", EmbeddingStoreFactory.hostAndPort("10.0.0.5", "6334"));
            assertEquals("db.example", EmbeddingStoreFactory.hostAndPort("db.example", null));
        }

        @Test
        @DisplayName("protection off (and the two-argument constructor): a private Elasticsearch builds, the metadata service is refused")
        void offAllowsPrivate() {
            var factory = new EmbeddingStoreFactory(gvr, sr, OFF);
            assertNotNull(factory.getOrCreate("kb-es-priv", store("elasticsearch", Map.of("serverUrl", "http://" + PRIVATE_HOST + ":9200")),
                    SecretAccess.outsideAgentGrants("test")));
            var legacy = new EmbeddingStoreFactory(gvr, sr);
            assertDoesNotThrow(
                    () -> legacy.getOrCreate("kb-es-legacy", store("elasticsearch", Map.of("serverUrl", "http://" + PRIVATE_HOST + ":9200")),
                            SecretAccess.outsideAgentGrants("test")));
            var e = assertThrows(IllegalArgumentException.class,
                    () -> legacy.getOrCreate("kb-q-meta", store("qdrant", Map.of("host", "169.254.169.254")),
                            SecretAccess.outsideAgentGrants("test")));
            assertTrue(e.getMessage().contains("instance-metadata"), e.getMessage());
        }
    }
}
