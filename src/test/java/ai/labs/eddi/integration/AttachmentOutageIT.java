/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import com.mongodb.MongoNamespace;
import com.mongodb.client.MongoDatabase;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a client is told of a conversation's files over HTTP, against the real
 * datastore: a refusal and an outage are different answers, and a {@code HEAD}
 * announces the length a {@code GET} sends.
 */
@QuarkusTest
@TestProfile(IntegrationTestProfile.class)
public class AttachmentOutageIT extends BaseIntegrationIT {

    private static final byte[] TEXT = "hello attachment".getBytes(StandardCharsets.UTF_8);
    private static final String FILES = "attachments.files";
    private static final String FILES_AWAY = "attachments_files_away";

    @Inject
    Instance<MongoDatabase> mongo;

    private String attachments;

    @BeforeEach
    void startConversation() throws Exception {
        ResourceId agent = setupAndDeployMinimalAgent();
        attachments = "conversations/" + createConversation(agent.id(), "attachment-outage-user").id() + "/attachments";
    }

    /**
     * Makes the stored files unreachable: a view that fails on every read, and that
     * takes no write, stands where they were.
     */
    protected void takeFilesAway() {
        MongoDatabase database = mongo.get();
        database.getCollection(FILES).renameCollection(new MongoNamespace(database.getName(), FILES_AWAY));
        database.createView(FILES, FILES_AWAY,
                List.of(new Document("$addFields", new Document("broken", new Document("$toInt", "$filename")))));
    }

    protected void bringFilesBack() {
        MongoDatabase database = mongo.get();
        database.getCollection(FILES).drop();
        database.getCollection(FILES_AWAY).renameCollection(new MongoNamespace(database.getName(), FILES));
    }

    /**
     * Sent with its length: a chunked body, as REST Assured sends one, is refused.
     */
    private HttpResponse<String> upload(String name, String mimeType, byte[] bytes) throws Exception {
        var body = new ByteArrayOutputStream();
        body.write(("--sep\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name + "\"\r\nContent-Type: " + mimeType
                + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(bytes);
        body.write("\r\n--sep--\r\n".getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + RestAssured.port + "/" + attachments))
                .header("Content-Type", "multipart/form-data; boundary=sep").POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static void assertAnswer(int status, String code, int answered, String body) {
        assertEquals(status, answered, body);
        assertEquals(code, JsonPath.from(body).getString("code"), body);
    }

    private static void assertAnswer(int status, String code, HttpResponse<String> response) {
        assertAnswer(status, code, response.statusCode(), response.body());
    }

    @Test
    @DisplayName("while the files are unreachable an upload is a server error, a refusal stays a 400, and listing names a code")
    void outage() throws Exception {
        assertEquals(201, upload("before.txt", "text/plain", TEXT).statusCode());

        takeFilesAway();
        try {
            assertAnswer(500, "ATTACHMENT_UPLOAD_FAILED", upload("a.txt", "text/plain", TEXT));
            assertAnswer(400, "ATTACHMENT_REJECTED", upload("fake.pdf", "application/pdf", new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10}));
            Response listed = given().get(attachments);
            assertAnswer(500, "ATTACHMENT_STORE_ERROR", listed.statusCode(), listed.asString());
            assertEquals("Failed to list attachments", listed.jsonPath().getString("error"));
        } finally {
            bringFilesBack();
        }

        assertEquals(201, upload("after.txt", "text/plain", TEXT).statusCode());
        assertEquals(2, given().get(attachments).jsonPath().getList("$").size(), "nothing of the failed upload was kept");
    }

    @Test
    @DisplayName("GET and HEAD of a small file send one Content-Length, and the same")
    void contentLength() throws Exception {
        String ref = JsonPath.from(upload("a.txt", "text/plain", TEXT).body()).getString("storageRef");

        for (Response response : List.of(given().get(attachments + "/" + ref), given().head(attachments + "/" + ref))) {
            assertEquals(200, response.statusCode());
            assertEquals(List.of(String.valueOf(TEXT.length)), response.headers().getValues("Content-Length"));
        }
    }
}
