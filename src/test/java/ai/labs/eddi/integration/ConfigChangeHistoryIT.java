/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;

/**
 * {@code GET …/{id}/changes} on a real store: what a save recorded comes back,
 * newest first, paged, and outlives the resource.
 */
@QuarkusTest
@TestProfile(IntegrationTestProfile.class)
@DisplayName("Configuration change history over REST")
public class ConfigChangeHistoryIT extends BaseIntegrationIT {

    private static final String ROOT_PATH = "/propertysetterstore/propertysetters/";
    private static final String BODY = """
            {"setOnActions":[{"actions":["a"],"setProperties":[{"name":"p","valueString":"v","scope":"conversation"}]}]}
            """;

    @Test
    @DisplayName("lists create, update and delete with the reason given")
    void listsTheChanges() throws Exception {
        ResourceId created = extractResourceId(createResource(BODY, ROOT_PATH));

        given().body(BODY).contentType(ContentType.JSON).header("X-EDDI-Change-Note", "Gr%C3%BCnde").header("X-EDDI-Client", "it")
                .put(ROOT_PATH + created.id() + VERSION_STRING + created.version()).then().statusCode(200);

        given().get(ROOT_PATH + created.id() + "/changes").then().statusCode(200)
                .body("$", hasSize(2))
                .body("[0].kind", equalTo("UPDATE"))
                .body("[0].resourceVersion", equalTo(created.version() + 1))
                .body("[0].basedOnVersion", equalTo(created.version()))
                .body("[0].note", equalTo("Gründe"))
                .body("[0].client", equalTo("it"))
                .body("[0].origin", equalTo("API"))
                .body("[0].at", notNullValue())
                .body("[1].kind", equalTo("CREATE"));

        given().get(ROOT_PATH + created.id() + "/changes?index=1&limit=1").then().statusCode(200)
                .body("$", hasSize(1)).body("[0].kind", equalTo("CREATE"));

        given().delete(ROOT_PATH + created.id() + VERSION_STRING + (created.version() + 1)).then().statusCode(200);
        given().get(ROOT_PATH + created.id() + "/changes").then().statusCode(200)
                .body("$", hasSize(3)).body("[0].kind", equalTo("DELETE"));
    }

    /**
     * The type a row is recorded under must be the one the store asks for, or its
     * history would read as empty.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/agentstore/agents", "/workflowstore/workflows", "/llmstore/llms", "/rulestore/rulesets", "/apicallstore/apicalls",
            "/mcpcallsstore/mcpcalls", "/ragstore/rags", "/outputstore/outputsets", "/parserstore/parsers", "/dictionarystore/dictionaries",
            "/snippetstore/snippets", "/channelstore/channels", "/connectionstore/connections", "/groupstore/groups"})
    @DisplayName("every store answers for its own resources")
    void everyStoreAnswers(String collection) {
        String body = switch (collection) {
            case "/snippetstore/snippets" -> "{\"name\":\"history_it\",\"content\":\"x\"}";
            case "/mcpcallsstore/mcpcalls" -> "{\"name\":\"history_it\",\"mcpServerUrl\":\"https://mcp.example.com/mcp\"}";
            case "/channelstore/channels" ->
                "{\"name\":\"history_it\",\"channelType\":\"slack\",\"platformConfig\":{\"channelId\":\"C0HISTORYIT\"},\"targets\":[{\"name\":\"a\",\"type\":\"AGENT\",\"targetId\":\"agent-1\"}],\"defaultTargetName\":\"a\"}";
            case "/connectionstore/connections" ->
                "{\"name\":\"history_it\",\"authType\":\"STATIC\",\"baseUrlAllowlist\":[\"https://api.example.com\"],\"staticAuth\":{\"headerName\":\"Authorization\",\"valueTemplate\":\"Bearer ${vault:history-it}\"}}";
            case "/groupstore/groups" ->
                "{\"name\":\"history_it\",\"members\":[{\"agentId\":\"agent-1\",\"displayName\":\"A\",\"speakingOrder\":1,\"memberType\":\"AGENT\"}]}";
            default -> "{}";
        };
        String location = given().body(body).contentType(ContentType.JSON).post(collection).then().log().ifValidationFails().statusCode(201).extract()
                .header("Location");
        String id = location.substring(location.lastIndexOf('/') + 1).replaceAll("\\?.*", "");

        given().get(collection + "/" + id + "/changes").then().statusCode(200).body("$", hasSize(1)).body("[0].kind", equalTo("CREATE"));
    }

    @Test
    @DisplayName("a resource with no entries answers an empty list, and an oversized page is refused")
    void emptyAndBounded() {
        given().get(ROOT_PATH + "0123456789abcdef01234567/changes").then().statusCode(200).body("$", hasSize(0));
        given().get(ROOT_PATH + "0123456789abcdef01234567/changes?limit=2147483647").then().statusCode(400);
    }
}
