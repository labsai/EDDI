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

    @Test
    @DisplayName("a resource with no entries answers an empty list, and an oversized page is refused")
    void emptyAndBounded() {
        given().get(ROOT_PATH + "0123456789abcdef01234567/changes").then().statusCode(200).body("$", hasSize(0));
        given().get(ROOT_PATH + "0123456789abcdef01234567/changes?limit=2147483647").then().statusCode(400);
    }
}
