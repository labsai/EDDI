/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A pause raised by the CONVERSATION_START turn, through the real store.
 * <p>
 * That turn runs before the conversation has an id, and the plan hash of a
 * pause covers the id. The pause is only decidable if the hash the store holds
 * is the one a decision re-derives from the conversation as loaded, which a
 * test on the live memory object cannot show: it needs the insert that creates
 * the id and the load that reads it back.
 */
@QuarkusTest
@TestProfile(IntegrationTestProfile.class)
public class HitlStartTurnPauseIT extends BaseIntegrationIT {

    private static final String TEST_USER_ID = "hitlStartTurnUser";

    private static ResourceId agentResourceId;
    private static boolean agentDeployed = false;

    @BeforeEach
    void setUpAgent() throws Exception {
        if (!agentDeployed) {
            agentResourceId = setupAndDeployAgent();
            agentDeployed = true;
        }
    }

    @AfterAll
    static void cleanup() {
        if (agentResourceId != null) {
            undeployAgentQuietly(agentResourceId.id(), agentResourceId.version());
        }
        agentDeployed = false;
    }

    @Test
    @DisplayName("a conversation that starts paused is approved with the plan hash its approval status reports")
    void approveWithPlanHash() throws Exception {
        String conversationId = createConversation(agentResourceId.id(), TEST_USER_ID).id();
        Response status = awaitState(conversationId, "AWAITING_HUMAN");
        String pauseId = status.jsonPath().getString("pauseId");
        String planHash = status.jsonPath().getString("planHash");
        assertNotNull(pauseId);
        assertNotNull(planHash, "a start-turn pause commits a plan hash like any other");

        given().contentType(ContentType.JSON)
                .body(String.format("{\"verdict\": \"APPROVED\", \"pauseId\": \"%s\", \"planHash\": \"%s\"}", pauseId, planHash))
                .post("agents/" + conversationId + "/resume")
                .then().assertThat().statusCode(200);

        awaitState(conversationId, "READY");
    }

    @Test
    @DisplayName("a conversation that starts paused is approved without a plan hash too")
    void approveWithoutPlanHash() throws Exception {
        String conversationId = createConversation(agentResourceId.id(), TEST_USER_ID).id();
        awaitState(conversationId, "AWAITING_HUMAN");

        given().contentType(ContentType.JSON)
                .body("{\"verdict\": \"APPROVED\"}")
                .post("agents/" + conversationId + "/resume")
                .then().assertThat().statusCode(200);

        awaitState(conversationId, "READY");
    }

    @Test
    @DisplayName("a conversation that starts paused can be rejected")
    void reject() throws Exception {
        String conversationId = createConversation(agentResourceId.id(), TEST_USER_ID).id();
        Response status = awaitState(conversationId, "AWAITING_HUMAN");

        given().contentType(ContentType.JSON)
                .body(String.format("{\"verdict\": \"REJECTED\", \"planHash\": \"%s\"}", status.jsonPath().getString("planHash")))
                .post("agents/" + conversationId + "/resume")
                .then().assertThat().statusCode(200);

        given().get("agents/" + conversationId + "/approval-status")
                .then().assertThat().statusCode(200)
                .body("state", equalTo("READY"));
    }

    /**
     * Polls the store-backed approval status until the state is reached (max ~10s).
     */
    private Response awaitState(String conversationId, String expectedState) throws InterruptedException {
        String lastState = null;
        for (int i = 0; i < 40; i++) {
            Response response = given().get("agents/" + conversationId + "/approval-status");
            if (response.statusCode() == 200) {
                lastState = response.jsonPath().getString("state");
                if (expectedState.equals(lastState)) {
                    return response;
                }
            }
            Thread.sleep(250);
        }
        fail("Conversation did not reach state " + expectedState + " within 10s (last state: " + lastState + ")");
        return null;
    }

    private ResourceId setupAndDeployAgent() throws Exception {
        // Fires on the first turn only: the rule has not occurred before it.
        String behavior = """
                {
                  "behaviorGroups": [
                    {
                      "name": "Start",
                      "behaviorRules": [
                        {
                          "name": "Pause_On_Start",
                          "actions": ["ask_supervisor", "PAUSE_CONVERSATION"],
                          "conditions": [
                            {
                              "type": "occurrence",
                              "configs": {"maxTimesOccurred": "0", "behaviorRuleName": "Pause_On_Start"},
                              "conditions": []
                            }
                          ]
                        }
                      ]
                    }
                  ]
                }""";
        String output = """
                {
                  "outputSet": [
                    {
                      "action": "ask_supervisor",
                      "timesOccurred": 0,
                      "outputs": [{"valueAlternatives": [{"type": "text", "text": "A supervisor approved this conversation."}]}]
                    }
                  ]
                }""";

        String locationBehavior = createResource(behavior, "/rulestore/rulesets");
        String locationOutput = createResource(output, "/outputstore/outputsets");
        String workflowBody = String.format("""
                {
                  "workflowSteps": [
                    {"type": "eddi://ai.labs.rules", "config": {"uri": "%s"}},
                    {"type": "eddi://ai.labs.output", "config": {"uri": "%s"}}
                  ]
                }""", locationBehavior, locationOutput);
        String locationWorkflow = createResource(workflowBody, "/workflowstore/workflows");
        String agentLocation = createResource(String.format("""
                {"packages": ["%s"]}""", locationWorkflow), "/agentstore/agents");

        ResourceId agentId = extractResourceId(agentLocation);
        deployAgent(agentId.id(), agentId.version());
        assertEquals(1, agentId.version());
        return agentId;
    }
}
