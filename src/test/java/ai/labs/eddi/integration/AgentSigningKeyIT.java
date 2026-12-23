/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The signing-key endpoints through the real HTTP stack, response filters
 * included.
 * <p>
 * The unit tests call {@code RestAgentStore} in process, so
 * {@code DocumentDescriptorFilter} never ran in them — and that filter is where
 * provisioning broke: generating a key answered a POST with 201, the filter
 * took it for a creation, tried to create a second descriptor for the agent,
 * and answered 500 with the agent already at the new version. Its descriptor
 * stayed behind, so every later save answered 404 and a conversation on a newer
 * version could not start. This walks the whole path: generate, save, turn
 * signing on, deploy, converse, revoke.
 */
@QuarkusTest
@TestProfile(IntegrationTestProfile.class)
public class AgentSigningKeyIT extends BaseIntegrationIT {

    private static final String AGENT_STORE = "/agentstore/agents/";
    private static final List<ResourceId> createdAgents = new ArrayList<>();

    @AfterAll
    static void cleanup() {
        for (ResourceId agent : createdAgents) {
            undeployAgentQuietly(agent.id(), agent.version());
        }
    }

    @Test
    @DisplayName("generate a key, save, turn signing on, deploy and converse, then revoke the key")
    void provisionSaveConverseRevoke() throws Exception {
        ResourceId agent = createMinimalAgent();
        String id = agent.id();

        // Generate: 200 (not 201) with Location at the new version.
        Response generated = given().post(AGENT_STORE + id + "/signing-keys" + VERSION_STRING + agent.version());
        generated.then().statusCode(200).header("location", endsWith(VERSION_STRING + 2));
        assertEquals(1, generated.jsonPath().getInt("version"));
        assertNotNull(generated.jsonPath().getString("publicKeyB64"));

        // The descriptor followed the agent: a save of the new version is answered,
        // not 404'd by the descriptor filter.
        Map<String, Object> config = readAgent(id, 2);
        Response saved = given().body(config).contentType(ContentType.JSON).put(AGENT_STORE + id + VERSION_STRING + 2);
        saved.then().statusCode(200).header("location", endsWith(VERSION_STRING + 3));

        // Signing on is accepted: the key is in the vault, and the identity the save
        // keeps is the stored one.
        config = readAgent(id, 3);
        config.put("security", Map.of("signInterAgentMessages", true));
        given().body(config).contentType(ContentType.JSON).put(AGENT_STORE + id + VERSION_STRING + 3)
                .then().statusCode(200).header("location", endsWith(VERSION_STRING + 4));
        createdAgents.add(new ResourceId(id, 4));

        // A conversation starts on the version reached through the key change.
        deployAgent(id, 4);
        assertNotNull(createConversation(id, "signing-key-it").id());

        // Revoke: 200, a new version recording it, and signing can no longer be kept
        // on.
        Response revoked = given().post(AGENT_STORE + id + "/signing-keys/1/revoke" + VERSION_STRING + 4);
        revoked.then().statusCode(200).header("location", endsWith(VERSION_STRING + 5));
        assertEquals(true, revoked.jsonPath().getBoolean("revoked"));
        config = readAgent(id, 5);
        given().body(config).contentType(ContentType.JSON).put(AGENT_STORE + id + VERSION_STRING + 5)
                .then().statusCode(400).body(containsString("Signing key v1 is revoked"));
    }

    /**
     * An agent moves from Ed25519 to ML-DSA through the real HTTP stack and the
     * real store: the algorithm, the superseded state and the minimum signature
     * algorithm are written by one request and read back by the next, and the
     * agent's own {@code PUT} carries them through the strict body parser.
     */
    @Test
    @DisplayName("an agent moves to ML-DSA: choose the algorithm, refuse a downgrade, supersede the old key, set and lower a minimum")
    void migrateToMlDsaSupersedeAndSetAMinimum() throws Exception {
        ResourceId agent = createMinimalAgent();
        String id = agent.id();
        String keys = AGENT_STORE + id + "/signing-keys";
        String minimum = AGENT_STORE + id + "/minimum-signature-algorithm/";

        // Ed25519 is made only when asked for, and the key says so.
        given().post(keys + VERSION_STRING + agent.version() + "&algorithm=Ed25519").then().statusCode(200)
                .header("location", endsWith(VERSION_STRING + 2))
                .body("algorithm", equalTo("Ed25519"));

        // A value that names no algorithm is refused, not read as the default.
        given().post(keys + VERSION_STRING + 2 + "&algorithm=ML-DSA").then().statusCode(400).body(containsString("ML-DSA-65"));

        // No algorithm named: the default, ML-DSA-65.
        Response mlDsa = given().post(keys + VERSION_STRING + 2);
        mlDsa.then().statusCode(200).header("location", endsWith(VERSION_STRING + 3)).body("algorithm", equalTo("ML-DSA-65"))
                .body("version", equalTo(2));
        assertTrue(mlDsa.jsonPath().getString("publicKeyB64").length() > 2_000, "an ML-DSA-65 public key is about 2.6 KB of Base64");

        // Read back from the store: both keys, each with its algorithm, and the key
        // that was replaced now has an expiry.
        JsonPath stored = given().get(AGENT_STORE + id + VERSION_STRING + 3).then().statusCode(200).extract().jsonPath();
        assertEquals("Ed25519", stored.getString("identity.keys[0].algorithm"));
        assertEquals("ML-DSA-65", stored.getString("identity.keys[1].algorithm"));
        assertTrue(stored.getLong("identity.keys[0].validUntilMs") > 0, "the replaced key got an expiry");
        assertEquals(0L, stored.getLong("identity.keys[1].validUntilMs"));

        // No downgrade: Ed25519 is weaker than the newest key.
        given().post(keys + VERSION_STRING + 3 + "&algorithm=Ed25519").then().statusCode(400).body(containsString("newest key"));

        // The agent's own save carries the new key fields through the strict body
        // parser, and signing on is accepted with the ML-DSA key.
        Map<String, Object> config = readAgent(id, 3);
        config.put("security", Map.of("signInterAgentMessages", true));
        given().body(config).contentType(ContentType.JSON).put(AGENT_STORE + id + VERSION_STRING + 3)
                .then().statusCode(200).header("location", endsWith(VERSION_STRING + 4));
        createdAgents.add(new ResourceId(id, 4));
        deployAgent(id, 4);
        assertNotNull(createConversation(id, "signing-key-it-ml-dsa").id());

        // The newest key cannot be superseded; the old one can.
        given().post(keys + "/2/supersede" + VERSION_STRING + 4).then().statusCode(409);
        Response superseded = given().post(keys + "/1/supersede" + VERSION_STRING + 4);
        superseded.then().statusCode(200).header("location", endsWith(VERSION_STRING + 5)).body("revoked", equalTo(false));
        long supersededAt = superseded.jsonPath().getLong("supersededAtMs");
        assertTrue(supersededAt > 0);
        stored = given().get(AGENT_STORE + id + VERSION_STRING + 5).then().statusCode(200).extract().jsonPath();
        assertEquals(supersededAt, stored.getLong("identity.keys[0].supersededAtMs"), "the state survives the store");
        assertNull(stored.get("identity.keys[1].supersededAtMs"));
        // Superseding again writes nothing.
        given().post(keys + "/1/supersede" + VERSION_STRING + 5).then().statusCode(200).header("location", endsWith(VERSION_STRING + 5));

        // A save can raise the minimum ...
        config = readAgent(id, 5);
        config.put("security", Map.of("signInterAgentMessages", true, "minimumSignatureAlgorithm", "ML-DSA-65"));
        given().body(config).contentType(ContentType.JSON).put(AGENT_STORE + id + VERSION_STRING + 5)
                .then().statusCode(200).header("location", endsWith(VERSION_STRING + 6));
        assertEquals("ML-DSA-65", given().get(AGENT_STORE + id + VERSION_STRING + 6).jsonPath().getString("security.minimumSignatureAlgorithm"));

        // ... and never lowers it: a body that says less, or nothing, keeps it.
        config = readAgent(id, 6);
        config.put("security", Map.of("signInterAgentMessages", true, "minimumSignatureAlgorithm", "Ed25519"));
        given().body(config).contentType(ContentType.JSON).put(AGENT_STORE + id + VERSION_STRING + 6)
                .then().statusCode(200).header("location", endsWith(VERSION_STRING + 7));
        assertEquals("ML-DSA-65", given().get(AGENT_STORE + id + VERSION_STRING + 7).jsonPath().getString("security.minimumSignatureAlgorithm"));
        config = readAgent(id, 7);
        config.put("security", Map.of("signInterAgentMessages", true));
        given().body(config).contentType(ContentType.JSON).put(AGENT_STORE + id + VERSION_STRING + 7)
                .then().statusCode(200).header("location", endsWith(VERSION_STRING + 8));
        assertEquals("ML-DSA-65", given().get(AGENT_STORE + id + VERSION_STRING + 8).jsonPath().getString("security.minimumSignatureAlgorithm"));

        // Raising it above the key the agent signs with is refused; so is a value
        // that names no algorithm.
        given().post(minimum + "ML-DSA-87" + VERSION_STRING + 8).then().statusCode(400).body(containsString("minimum signature algorithm"));
        given().post(minimum + "ML-DSA" + VERSION_STRING + 8).then().statusCode(400);

        // Lowering is the admin call, which names the new value in its path.
        given().post(minimum + "none" + VERSION_STRING + 8).then().statusCode(200).header("location", endsWith(VERSION_STRING + 9));
        assertNull(given().get(AGENT_STORE + id + VERSION_STRING + 9).jsonPath().get("security.minimumSignatureAlgorithm"));
        assertEquals(true, given().get(AGENT_STORE + id + VERSION_STRING + 9).jsonPath().getBoolean("security.signInterAgentMessages"));
    }

    private static Map<String, Object> readAgent(String id, int version) {
        JsonPath body = given().get(AGENT_STORE + id + VERSION_STRING + version).then().statusCode(200).extract().jsonPath();
        return body.getMap("");
    }

    private ResourceId createMinimalAgent() throws Exception {
        String dictionary = load("agentengine/dictionary.json");
        String behavior = load("agentengine/rules.json");
        String output = load("agentengine/output.json");

        String locationDictionary = createResource(dictionary, "/dictionarystore/dictionaries");
        String locationBehavior = createResource(behavior, "/rulestore/rulesets");
        String locationOutput = createResource(output, "/outputstore/outputsets");

        String workflow = String.format("""
                {
                  "workflowSteps": [
                    {
                      "type": "eddi://ai.labs.parser",
                      "config": {},
                      "extensions": {
                        "dictionaries": [
                          {"type": "eddi://ai.labs.parser.dictionaries.regular", "config": {"uri": "%s"}}
                        ],
                        "corrections": []
                      }
                    },
                    {"type": "eddi://ai.labs.rules", "config": {"uri": "%s"}},
                    {"type": "eddi://ai.labs.output", "config": {"uri": "%s"}}
                  ]
                }""", locationDictionary, locationBehavior, locationOutput);

        String locationWorkflow = createResource(workflow, "/workflowstore/workflows");
        String agentLocation = createResource(String.format("""
                {"workflows": ["%s"]}""", locationWorkflow), AGENT_STORE);
        return extractResourceId(agentLocation);
    }
}
