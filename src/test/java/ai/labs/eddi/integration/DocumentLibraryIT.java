/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.builder.RequestSpecBuilder;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The document libraries over real HTTP: what only the running server shows,
 * that a HEAD request reaches the GET method as a HEAD, and that a save finds
 * the background jobs of the deployment.
 */
@QuarkusTest
@TestProfile(DocumentLibraryTestProfile.class)
@DisplayName("Document library over HTTP")
public class DocumentLibraryIT extends BaseIntegrationIT {

    private static final String TEAM = "team:engineering";
    private static final String DOCUMENTS = "/documentlibrary/documents";

    private static RequestSpecification as(String user) {
        return given().header(TestHeaderIdentityMechanism.USER_HEADER, user)
                .header(TestHeaderIdentityMechanism.ROLES_HEADER, "eddi-admin,eddi-user")
                .header(TestHeaderIdentityMechanism.GROUPS_HEADER, "engineering");
    }

    /** A conversation of {@code user}, with an agent of their own. */
    private String conversationOf(String user) throws Exception {
        ResourceId agent;
        RestAssured.requestSpecification = new RequestSpecBuilder().addHeader(TestHeaderIdentityMechanism.USER_HEADER, user)
                .addHeader(TestHeaderIdentityMechanism.ROLES_HEADER, "eddi-admin,eddi-user").build();
        try {
            agent = setupAndDeployMinimalAgent();
        } finally {
            RestAssured.requestSpecification = null;
        }
        Response started = as(user).post("/agents/" + agent.id() + "/start?environment=production");
        assertEquals(201, started.statusCode(), started.asString());
        return extractResourceId(started.getHeader("location")).id();
    }

    private String upload(String user, String conversationId, Path pdf) {
        Response uploaded = as(user).multiPart("file", pdf.toFile(), "application/pdf")
                .post("/conversations/" + conversationId + "/attachments");
        assertEquals(201, uploaded.statusCode(), uploaded.asString());
        return uploaded.jsonPath().getString("storageRef");
    }

    private Response save(String user, String conversationId, String storageRef, String team) {
        Map<String, String> body = new HashMap<>(Map.of("conversationId", conversationId, "storageRef", storageRef));
        if (team != null) {
            body.put("team", team);
        }
        return as(user).contentType(ContentType.JSON).body(body).post(DOCUMENTS);
    }

    @Test
    @DisplayName("a HEAD request for a team document's content answers its headers and is not audited as a download; a GET is")
    void headIsNoDownload(@TempDir Path dir) throws Exception {
        Path pdf = Files.write(dir.resolve("handbook.pdf"), PdfFixtures.plain(2));
        String conversationId = conversationOf("alice");
        Response added = save("alice", conversationId, upload("alice", conversationId, pdf), TEAM);
        assertEquals(201, added.statusCode(), added.asString());
        String ref = added.jsonPath().getString("ref");
        String content = DOCUMENTS + "/" + ref + "/content?team=" + TEAM;

        Response head = as("alice").head(content);
        assertEquals(200, head.statusCode());
        assertEquals(String.valueOf(Files.size(pdf)), head.getHeader("Content-Length"));
        assertEquals(0, head.asByteArray().length);
        Response get = as("alice").get(content);
        assertEquals(200, get.statusCode());
        assertEquals(Files.size(pdf), get.asByteArray().length);

        // One flush stores its records in no fixed order, but flushes follow each
        // other.
        // The restore is made once the removal's record is there, so it belongs to a
        // later flush: when its record is there too, so are those of the HEAD and the
        // GET.
        String document = DOCUMENTS + "/" + ref;
        assertEquals(200, as("alice").delete(document + "?team=" + TEAM).statusCode());
        awaitAction(ref, "TEAM_LIBRARY_REMOVED");
        assertEquals(200, as("alice").post(document + "/restore?team=" + TEAM).statusCode());
        List<String> actions = awaitAction(ref, "TEAM_LIBRARY_RESTORED");
        assertEquals(1, actions.stream().filter("TEAM_LIBRARY_DOWNLOADED"::equals).count(), actions.toString());
    }

    /** The recorded actions of a document, once {@code action} is among them. */
    private static List<String> awaitAction(String ref, String action) throws InterruptedException {
        List<String> actions = List.of();
        for (int i = 0; i < 60 && !actions.contains(action); i++) {
            TimeUnit.MILLISECONDS.sleep(500);
            Response records = as("alice").get("/auditstore/document-library?document=" + ref);
            assertEquals(200, records.statusCode(), records.asString());
            actions = records.jsonPath().getList("input.action");
        }
        assertTrue(actions.contains(action), actions.toString());
        return actions;
    }

    @Test
    @DisplayName("a large PDF is saved once it is read: the save starts the reading, and answers STILL_READING until it is done")
    void largePdfIsSavedOnceRead(@TempDir Path dir) throws Exception {
        String conversationId = conversationOf("alice");
        String ref = upload("alice", conversationId, large(dir));

        Response early = save("alice", conversationId, ref, null);
        assertEquals(409, early.statusCode(), early.asString());
        assertEquals("STILL_READING", early.jsonPath().getString("code"), early.asString());

        Response saved = early;
        for (int i = 0; i < 240 && saved.statusCode() == 409; i++) {
            assertEquals("STILL_READING", saved.jsonPath().getString("code"), saved.asString());
            TimeUnit.MILLISECONDS.sleep(500);
            saved = save("alice", conversationId, ref, null);
        }
        assertEquals(201, saved.statusCode(), saved.asString());
    }

    @Test
    @DisplayName("while the user's data may not be processed, the save says so instead of asking for another try")
    void restrictedUserIsToldSo(@TempDir Path dir) throws Exception {
        String conversationId = conversationOf("rita");
        String ref = upload("rita", conversationId, large(dir));
        Response restricted = as("adam").post("/admin/gdpr/rita/restrict");
        assertTrue(restricted.statusCode() < 300, restricted.asString());
        try {
            Response refused = save("rita", conversationId, ref, null);
            assertEquals(409, refused.statusCode(), refused.asString());
            assertEquals("PROCESSING_RESTRICTED", refused.jsonPath().getString("code"), refused.asString());
        } finally {
            as("adam").delete("/admin/gdpr/rita/restrict");
        }
        assertNotEquals("PROCESSING_RESTRICTED", save("rita", conversationId, ref, null).jsonPath().getString("code"));
    }

    private static Path large(Path dir) throws Exception {
        Path pdf = PdfFixtures.largeTo(dir.resolve("large.pdf"), 30, 10, 300_000);
        assertTrue(Files.size(pdf) > 100_000, "above the limit of a file read without a job");
        return pdf;
    }
}
