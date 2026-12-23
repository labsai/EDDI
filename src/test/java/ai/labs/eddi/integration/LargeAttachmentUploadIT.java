/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import io.restassured.RestAssured;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WP-4.5 end to end, in the real image, on MongoDB and on PostgreSQL: a
 * generated PDF of 300 MB is uploaded as multipart into a container whose heap
 * is 256 MB — reading the file into memory anywhere on the way would end in an
 * OutOfMemoryError — streamed into the blob backend, processed in the
 * background (the agent sets {@code large.processOnUpload}), and its outline is
 * read back from the structure endpoint. Around it: a non-PDF large file is
 * refused with nothing stored, upload by URL refuses metadata, loopback and
 * in-network addresses, and two parallel large uploads cannot together exceed
 * the user's byte quota.
 */
class LargeAttachmentUploadIT extends BaseIntegrationIT {

    private static final long MB = 1024L * 1024;
    private static final long FIXTURE_BYTES = 300 * MB;
    /** Smaller than the fixture, so the file cannot be held in memory. */
    private static final String HEAP = "-Xmx256m";
    private static final int FIXTURE_PAGES = 1_200;
    private static final String USER = "large-upload-it-user";
    private static final Duration PROCESSING_TIMEOUT = Duration.ofMinutes(10);

    private static final ImageFromDockerfile IMAGE = ContainerBaseIT.buildEddiImage("eddi-large-upload-it");

    private static Path dir;
    private static Path pdf;
    private static Path notPdf;

    @BeforeAll
    static void writeFixtures() throws IOException {
        dir = Files.createTempDirectory("eddi-large-upload-it-");
        pdf = PdfFixtures.largeTo(dir.resolve("large.pdf"), FIXTURE_PAGES, 100, FIXTURE_BYTES);
        notPdf = dir.resolve("large.png");
        byte[] block = new byte[(int) MB];
        byte[] png = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        try (var out = Files.newOutputStream(notPdf)) {
            System.arraycopy(png, 0, block, 0, png.length);
            out.write(block);
            Arrays.fill(block, 0, png.length, (byte) 0);
            for (int i = 0; i < 29; i++) {
                out.write(block);
            }
        }
    }

    @AfterAll
    static void deleteFixtures() throws IOException {
        if (dir != null) {
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    @Test
    @SuppressWarnings("resource")
    void onMongoDb() throws Exception {
        try (Network network = Network.newNetwork();
                MongoDBContainer mongo = new MongoDBContainer("mongo:7.0.43").withNetwork(network).withNetworkAliases("mongodb")) {
            mongo.start();
            try (GenericContainer<?> eddi = eddi(network).withEnv("MONGODB_CONNECTIONSTRING", "mongodb://mongodb:27017/eddi")) {
                eddi.start();
                scenario(eddi, "mongodb");
            }
        }
    }

    @Test
    @SuppressWarnings("resource")
    void onPostgres() throws Exception {
        try (Network network = Network.newNetwork();
                PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine").withNetwork(network)
                        .withNetworkAliases("postgres").withDatabaseName("eddi").withUsername("eddi").withPassword("eddi")) {
            postgres.start();
            try (GenericContainer<?> eddi = eddi(network).withEnv("EDDI_DATASTORE_TYPE", "postgres").withEnv("QUARKUS_PROFILE", "postgres")
                    .withEnv("QUARKUS_DATASOURCE_ACTIVE", "true").withEnv("QUARKUS_DATASOURCE_DB_KIND", "postgresql")
                    .withEnv("QUARKUS_DATASOURCE_JDBC_URL", "jdbc:postgresql://postgres:5432/eddi")
                    .withEnv("QUARKUS_DATASOURCE_USERNAME", "eddi").withEnv("QUARKUS_DATASOURCE_PASSWORD", "eddi")
                    .withEnv("QUARKUS_MONGODB_DEVSERVICES_ENABLED", "false").withEnv("QUARKUS_MONGODB_HEALTH_ENABLED", "false")) {
                eddi.start();
                scenario(eddi, "postgres");
            }
        }
    }

    @SuppressWarnings("resource")
    private static GenericContainer<?> eddi(Network network) {
        return new GenericContainer<>(IMAGE).withNetwork(network).withExposedPorts(7070)
                .withEnv("QUARKUS_OIDC_TENANT_ENABLED", "false").withEnv("AUTHORIZATION_ENABLED", "false")
                .withEnv("EDDI_SECURITY_ALLOW_UNAUTHENTICATED", "true").withEnv("EDDI_MCP_ALLOW_UNAUTHENTICATED", "true")
                .withEnv("EDDI_SECRETSTORE_ALLOW_UNAUTHENTICATED", "true")
                // a small heap: the file is larger than it
                .withEnv("JAVA_OPTS_APPEND", HEAP)
                // the properties to raise together (attachments-guide.md → Large uploads)
                .withEnv("EDDI_ATTACHMENTS_LARGE_MAX_SIZE_BYTES", String.valueOf(400 * MB))
                .withEnv("QUARKUS_HTTP_LIMITS_MAX_BODY_SIZE", "401M")
                // room for the fixture twice, not three times: the parallel pair must split
                .withEnv("EDDI_ATTACHMENTS_MAX_TOTAL_BYTES_PER_USER", String.valueOf(700 * MB))
                .waitingFor(Wait.forHttp("/q/health/ready").forPort(7070).withStartupTimeout(Duration.ofSeconds(180)));
    }

    private void scenario(GenericContainer<?> eddi, String databaseHost) throws Exception {
        assertEquals(HEAP, lastXmx(eddi), "the server runs on the small heap");
        RestAssured.baseURI = "http://localhost";
        RestAssured.port = eddi.getMappedPort(7070);
        RestAssured.config = RestAssuredConfig.config()
                .httpClient(HttpClientConfig.httpClientConfig().setParam("http.socket.timeout", 600_000).setParam("http.connection.timeout", 10_000));

        String conversationId = conversationWithProcessingOnUpload();

        // 1. The large PDF: streamed, stored, processed, its outline read back.
        Response uploaded = upload(conversationId, pdf, "large.pdf", "application/pdf");
        assertEquals(201, uploaded.statusCode(), uploaded.asString());
        assertEquals(Files.size(pdf), uploaded.jsonPath().getLong("sizeBytes"));
        String storageRef = uploaded.jsonPath().getString("storageRef");
        String state = uploaded.jsonPath().getString("processingState");
        assertTrue(List.of("queued", "running", "ready").contains(state), "processing was requested on upload: " + state);

        Response structure = awaitOutline(conversationId, storageRef);
        List<String> titles = structure.jsonPath().getList("outline.title");
        assertFalse(titles.isEmpty(), structure.asString());
        assertEquals(FIXTURE_PAGES, structure.jsonPath().getInt("pageCount"), structure.asString());
        assertTrue(eddi.isRunning(), "the container survived the upload and the reading on a heap smaller than the file");

        // 2. A large file that is not a PDF: refused after its first bytes, nothing
        // stored.
        int before = attachmentCount(conversationId);
        Response png = upload(conversationId, notPdf, "large.png", "image/png");
        assertEquals(400, png.statusCode(), png.asString());
        assertEquals("ATTACHMENT_TYPE_NOT_ALLOWED", png.jsonPath().getString("code"));
        assertEquals(before, attachmentCount(conversationId));

        // 3. By URL: metadata, loopback and an address inside the network are refused.
        for (String url : List.of("http://169.254.169.254/latest/meta-data/", "http://localhost:7070/q/health",
                "http://" + databaseHost + ":5432/", "file:///etc/passwd")) {
            Response refused = given().contentType(ContentType.JSON).body(Map.of("url", url))
                    .post("/conversations/" + conversationId + "/attachments/from-url");
            assertEquals(400, refused.statusCode(), url + " → " + refused.asString());
            assertEquals("URL_UPLOAD_REFUSED", refused.jsonPath().getString("code"), url);
            // refused by the policy, not a download that failed
            String expected = url.startsWith("file:") ? "Only http and https" : "not allowed";
            assertTrue(refused.jsonPath().getString("error").contains(expected), url + " → " + refused.asString());
        }
        assertEquals(before, attachmentCount(conversationId));

        // 4. Two large uploads at once into a fresh conversation of the same user: the
        // quota (700 MiB, 300 MiB already used) holds one more 300 MiB file, not two.
        String other = conversationWithProcessingOnUpload();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Response>> both = new ArrayList<>();
            both.add(() -> upload(other, pdf, "a.pdf", "application/pdf"));
            both.add(() -> upload(other, pdf, "b.pdf", "application/pdf"));
            List<Integer> statuses = new ArrayList<>();
            List<String> bodies = new ArrayList<>();
            for (Future<Response> result : pool.invokeAll(both)) {
                statuses.add(result.get().statusCode());
                bodies.add(result.get().asString());
            }
            assertEquals(1, statuses.stream().filter(s -> s == 201).count(), bodies.toString());
            assertEquals(1, statuses.stream().filter(s -> s == 400).count(), bodies.toString());
            assertTrue(bodies.stream().anyMatch(b -> b.contains("\"quota\":\"user\"")), bodies.toString());
            assertEquals(1, attachmentCount(other));
        } finally {
            pool.shutdownNow();
        }
    }

    /** The last {@code -Xmx} on the command line of the server's JVM. */
    private static String lastXmx(GenericContainer<?> eddi) throws Exception {
        var result = eddi.execInContainer("sh", "-c",
                "for p in /proc/[0-9]*; do tr '\\000' ' ' < \"$p/cmdline\" 2>/dev/null; echo; done | grep quarkus-run.jar | grep -v grep");
        String line = result.getStdout().lines().filter(l -> l.contains("java")).findFirst()
                .orElseThrow(() -> new AssertionError("no java process: " + result.getStdout() + result.getStderr()));
        String last = null;
        for (String argument : line.split(" ")) {
            if (argument.startsWith("-Xmx")) {
                last = argument;
            }
        }
        return last;
    }

    private static Response upload(String conversationId, Path file, String name, String type) {
        RequestSpecification request = given().multiPart("file", file.toFile(), type);
        return request.post("/conversations/" + conversationId + "/attachments");
    }

    private static int attachmentCount(String conversationId) {
        Response list = given().get("/conversations/" + conversationId + "/attachments");
        assertEquals(200, list.statusCode(), list.asString());
        return list.jsonPath().getList("$").size();
    }

    private static Response awaitOutline(String conversationId, String storageRef) throws InterruptedException {
        long deadline = System.nanoTime() + PROCESSING_TIMEOUT.toNanos();
        Response last = null;
        while (System.nanoTime() < deadline) {
            last = given().get("/conversations/" + conversationId + "/attachments/" + storageRef + "/structure");
            assertEquals(200, last.statusCode(), last.asString());
            String state = last.jsonPath().getString("state");
            List<?> outline = last.jsonPath().getList("outline");
            if (outline != null && !outline.isEmpty() && last.jsonPath().get("pageCount") != null) {
                return last;
            }
            assertFalse(List.of("failed", "cancelled", "unavailable").contains(state), last.asString());
            Thread.sleep(2_000);
        }
        throw new AssertionError("no outline within " + PROCESSING_TIMEOUT + ": " + (last == null ? "" : last.asString()));
    }

    /**
     * An agent with one LLM task that has the document tools and asks for large
     * documents to be processed on upload. No model is ever called.
     */
    private String conversationWithProcessingOnUpload() throws InterruptedException {
        String llm = """
                {
                  "tasks": [
                    {
                      "id": "reader",
                      "type": "openai",
                      "actions": ["send_message"],
                      "parameters": {"apiKey": "sk-test-not-real", "modelName": "gpt-4o-mini"},
                      "documents": {"structure": "ON_DEMAND", "large": {"processOnUpload": true}}
                    }
                  ]
                }""";
        String llmLocation = created(given().contentType(ContentType.JSON).body(llm).post("/llmstore/llms"));
        String workflow = """
                {"workflowSteps": [{"type": "eddi://ai.labs.llm", "config": {"uri": "%s"}}]}""".formatted(llmLocation);
        String workflowLocation = created(given().contentType(ContentType.JSON).body(workflow).post("/workflowstore/workflows"));
        String agentLocation = created(given().contentType(ContentType.JSON).body("""
                {"packages": ["%s"]}""".formatted(workflowLocation)).post("/agentstore/agents"));
        ResourceId agent = extractResourceId(agentLocation);
        deployAgent(agent.id(), agent.version());
        return createConversation(agent.id(), USER).id();
    }

    private static String created(Response response) {
        assertEquals(201, response.statusCode(), response.asString());
        return response.getHeader("location");
    }
}
