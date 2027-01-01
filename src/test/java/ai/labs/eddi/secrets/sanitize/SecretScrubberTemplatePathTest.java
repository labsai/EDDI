/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Template paths and body templates must leave an agent export as written. The
 * entropy heuristic rewrote a behavior rule's {@code valuePath}, an LLM task's
 * {@code pathToTargetArray} and an httpcall body template that carried a vault
 * reference to {@code ${vault:REDACTED}}, and the archive imported into a
 * broken agent. Each config is checked in its real nesting, because the parent
 * field names decide which rules apply.
 */
class SecretScrubberTemplatePathTest {

    private static final String HIGH_ENTROPY = "AbCdEfGh1234567890XyZ";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SecretScrubber scrubber = new SecretScrubber(objectMapper);

    private static String behaviorWithValuePath(String valuePath) {
        return """
                {"behaviorGroups": [{"name": "tracking", "behaviorRules": [{"name": "has tracking object", "actions": ["track"],
                  "conditions": [{"type": "dynamicvaluematcher", "configs": {"valuePath": "%s"}}]}]}]}
                """.formatted(valuePath);
    }

    private static String llmWithTargetArray(String path) {
        return """
                {"tasks": [{"id": "llm", "type": "openai", "actions": ["*"], "postResponse": {"qrBuildInstructions": [
                  {"pathToTargetArray": "%s", "iterationObjectName": "qr", "quickReplyValue": "{qr.value}",
                   "quickReplyExpressions": "{qr.expressions}"}]}}]}
                """.formatted(path);
    }

    private String httpCallWithBody(String body) throws Exception {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("method", "post");
        request.put("path", "/events");
        request.putObject("headers").put("Content-Type", "application/json");
        request.put("body", body);
        ObjectNode call = objectMapper.createObjectNode();
        call.put("name", "track");
        call.putArray("actions").add("track");
        call.set("request", request);
        ObjectNode root = objectMapper.createObjectNode();
        root.putArray("httpCalls").add(call);
        return objectMapper.writeValueAsString(root);
    }

    private void assertUnchanged(String json) throws Exception {
        JsonNode before = objectMapper.readTree(json);
        JsonNode after = objectMapper.readTree(scrubber.scrubJson(json));
        assertEquals(before, after, "the export must keep this config as written");
    }

    private String bodyOf(String scrubbed) throws Exception {
        return objectMapper.readTree(scrubbed).at("/httpCalls/0/request/body").asText();
    }

    @Nested
    @DisplayName("left as written")
    class Preserved {

        @ParameterizedTest
        @ValueSource(strings = {"properties.trackingObj", "properties.userDisplayName", "memory.current.output", "conversationInfo.conversationId"})
        @DisplayName("a behavior rule's valuePath")
        void valuePath(String path) throws Exception {
            assertUnchanged(behaviorWithValuePath(path));
        }

        @Test
        @DisplayName("an LLM task's qrBuildInstructions pathToTargetArray")
        void pathToTargetArray() throws Exception {
            assertUnchanged(llmWithTargetArray("properties.aiOutputObject.quickReplies.orEmpty"));
        }

        @Test
        @DisplayName("an httpcall body that is a Qute JSON template")
        void bodyTemplate() throws Exception {
            assertUnchanged(httpCallWithBody("""
                    {
                      "userId": "{userInfo.userId}",
                      "conversationId": "{conversationInfo.conversationId}",
                      "event": "conversation_started",
                      "data": {json:serialize(properties.trackingObj)}
                    }"""));
        }

        @Test
        @DisplayName("an httpcall body template that also carries a vault reference")
        void bodyTemplateWithVaultReference() throws Exception {
            assertUnchanged(httpCallWithBody("""
                    {
                      "writeKey": "${vault:tracking-write-key}",
                      "userId": "{userInfo.userId}",
                      "userDisplayName": "{properties.userDisplayName}",
                      "conversationId": "{conversationInfo.conversationId}",
                      "event": "conversation_started",
                      "data": {json:serialize(properties.trackingObj)}
                    }"""));
        }
    }

    @Nested
    @DisplayName("siblings found by sweeping docs/agent-configs")
    class Siblings {

        @Test
        @DisplayName("an httpcall request.path of plain words")
        void requestPath() throws Exception {
            assertUnchanged(
                    "{\"httpCalls\": [{\"name\": \"setup\", \"request\": {\"method\": \"post\", \"path\": \"/administration/agents/setup\"}}]}");
            assertUnchanged(
                    "{\"httpCalls\": [{\"name\": \"list\", \"request\": {\"method\": \"get\", \"path\": \"/api/v1/administration/agents\"}}]}");
        }

        @Test
        @DisplayName("an LLM task id and a connection authType")
        void idAndAuthType() throws Exception {
            assertUnchanged("{\"tasks\": [{\"id\": \"googleWorkspaceAssistant\", \"type\": \"openai\"}]}");
            assertUnchanged("{\"authType\": \"OAUTH2_AUTHORIZATION_CODE\"}");
        }

        @Test
        @DisplayName("a path with a credential segment is still redacted")
        void credentialSegment() {
            String scrubbed = scrubber.scrubJson("{\"request\": {\"path\": \"/hooks/" + HIGH_ENTROPY + "\"}}");

            assertFalse(scrubbed.contains(HIGH_ENTROPY), scrubbed);
        }
    }

    @Nested
    @DisplayName("still redacted")
    class StillRedacted {

        @Test
        @DisplayName("a high-entropy literal under a neutral name")
        void highEntropyLiteral() {
            String scrubbed = scrubber.scrubJson("{\"note\": \"" + HIGH_ENTROPY + "\"}");

            assertFalse(scrubbed.contains(HIGH_ENTROPY), scrubbed);
        }

        @Test
        @DisplayName("a key pasted behind a template root is not an identifier path")
        void keyBehindTemplateRoot() {
            String value = "properties.AbCd-EfGh+1234/567890XyZ";
            String scrubbed = scrubber.scrubJson(behaviorWithValuePath(value));

            assertFalse(scrubbed.contains(value), scrubbed);
        }

        @Test
        @DisplayName("a plaintext key beside a vault reference in a body template redacts the body")
        void plaintextBesideVaultReferenceInBody() throws Exception {
            String body = """
                    {"writeKey": "${vault:tracking-write-key}", "fallback": "%s", "data": {json:serialize(properties.x)}}"""
                    .formatted(HIGH_ENTROPY);

            String scrubbed = bodyOf(scrubber.scrubJson(httpCallWithBody(body)));

            assertFalse(scrubbed.contains(HIGH_ENTROPY), scrubbed);
        }

        @ParameterizedTest
        @ValueSource(strings = {"\"t\": \"{properties.t.or('" + HIGH_ENTROPY + "')}\"", "\"t\": \"{" + HIGH_ENTROPY + "}\"",
                "\"" + HIGH_ENTROPY + "\": \"x\""})
        @DisplayName("a key inside a Qute expression or used as a member name, beside a vault reference")
        void keyInExpressionOrMemberName(String member) throws Exception {
            String body = "{\"writeKey\": \"${vault:k}\", " + member + ", \"data\": {json:serialize(properties.x)}}";

            String scrubbed = bodyOf(scrubber.scrubJson(httpCallWithBody(body)));

            assertFalse(scrubbed.contains(HIGH_ENTROPY), scrubbed);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/webhook/Xk9pQ2mL7zR4t", "/aB3dE5gH7jK9/mN1pQ3rS5tU7/vW9xY1zA3bC", "/aB3dE5g/H7jK9mN/pQ1rS3t/U5vW7xY"})
        @DisplayName("a path whose credential segments are each too short to judge alone")
        void shortCredentialSegments(String path) {
            String scrubbed = scrubber.scrubJson("{\"request\": {\"path\": \"" + path + "\"}}");

            assertFalse(scrubbed.contains(path), scrubbed);
        }

        @Test
        @DisplayName("an id holding a random token")
        void randomId() {
            String scrubbed = scrubber.scrubJson("{\"request\": {\"queryParams\": {\"id\": \"" + HIGH_ENTROPY + "\"}}}");

            assertFalse(scrubbed.contains(HIGH_ENTROPY), scrubbed);
        }

        @Test
        @DisplayName("a plaintext key beside a vault reference in free text")
        void plaintextBesideVaultReference() {
            String scrubbed = scrubber.scrubJson("{\"description\": \"${vault:k} " + HIGH_ENTROPY + "\"}");

            assertFalse(scrubbed.contains(HIGH_ENTROPY), scrubbed);
        }

        @Test
        @DisplayName("a credential-named field holding a path is still judged by its name")
        void credentialNameWins() {
            String scrubbed = scrubber.scrubJson("{\"apiKey\": \"properties.trackingObj\", \"password\": \"aaaa\"}");

            assertFalse(scrubbed.contains("properties.trackingObj"), scrubbed);
            assertFalse(scrubbed.contains("aaaa"), scrubbed);
        }

        @Test
        @DisplayName("a literal Authorization header in an httpcall")
        void authorizationHeader() {
            String scrubbed = scrubber.scrubJson("{\"request\": {\"headers\": {\"Authorization\": \"Bearer aaaaaaaa\"}, \"body\": \"{}\"}}");

            assertFalse(scrubbed.contains("aaaaaaaa"), scrubbed);
            assertTrue(scrubbed.contains(SecretScrubber.REDACTED), scrubbed);
        }
    }

    @Nested
    @DisplayName("export-only exemptions")
    class ExportOnly {

        /** Letters-only segments under the length floor, random as a whole. */
        private static final String SHORT_SEGMENT_CREDENTIAL = "/kQzWmXpLvB/rTnHjDsYcF/wGbNqZxMt";

        @Test
        @DisplayName("containsCredential (migration, change notes) judges a relative path whole")
        void containsCredentialIsStrict() throws Exception {
            String json = "{\"request\": {\"path\": \"" + SHORT_SEGMENT_CREDENTIAL + "\"}}";

            // The export keeps a path whose segments are each under the floor ...
            assertUnchanged(json);
            // ... but the callers that keep a value out of storage never take that
            // exemption.
            assertTrue(scrubber.containsCredential(json));
            assertTrue(scrubber.containsCredential("{\"value\": \"" + SHORT_SEGMENT_CREDENTIAL + "\"}"));
        }

        @Test
        @DisplayName("a quoted opaque word before a colon in prose is not taken for a member name")
        void quotedProseIsNotAMemberName() {
            String scrubbed = scrubber.scrubJson("{\"description\": \"${vault:k} the key is \\\"kQzWmXpLvBrTnHjDsYcF\\\": use it\"}");

            assertFalse(scrubbed.contains("kQzWmXpLvBrTnHjDsYcF"), scrubbed);
        }

        @Test
        @DisplayName("a letters-only credential in a query parameter or header named id is judged")
        void idInRequestMaterialIsJudged() {
            String credential = "kQzWmXpLvBrTnHjDsYcF";
            assertFalse(scrubber.scrubJson("{\"request\": {\"queryParams\": {\"id\": \"" + credential + "\"}}}").contains(credential));
            assertFalse(scrubber.scrubJson("{\"request\": {\"headers\": {\"id\": \"" + credential + "\"}}}").contains(credential));
            assertFalse(scrubber.scrubJson("{\"request\": {\"queryParams\": \"{\\\"id\\\": \\\"" + credential + "\\\"}\"}}").contains(credential));
        }

        @Test
        @DisplayName("a random letters-only member name beside a vault reference is not hidden")
        void randomMemberNameIsJudged() {
            String credential = "kQzWmXpLvBrTnHjDsYcF";
            String scrubbed = scrubber.scrubJson("{\"request\": {\"body\": \"{\\\"" + credential + "\\\": 1, \\\"k\\\": \\\"${vault:k}\\\"}\"}}");

            assertFalse(scrubbed.contains(credential), scrubbed);
        }

        @Test
        @DisplayName("a key-like dotted literal in a quoted Qute argument is judged, an unquoted path is not")
        void quotedQuteArgumentIsNotAPointer() {
            String key = "properties.kQzWmXpLvBrTnHjDsYcF";
            String quoted = scrubber
                    .scrubJson("{\"request\": {\"body\": \"{\\\"t\\\": \\\"{properties.t.or('" + key + "')}\\\", \\\"k\\\": \\\"${vault:k}\\\"}\"}}");
            assertFalse(quoted.contains(key), quoted);

            String unquoted = scrubber.scrubJson("{\"request\": {\"body\": \"{\\\"t\\\": \\\"{" + key + "}\\\", \\\"k\\\": \\\"${vault:k}\\\"}\"}}");
            assertTrue(unquoted.contains(key), unquoted);
        }

        @Test
        @DisplayName("a path-shaped literal in a header or query parameter is judged, in a behavior field it is not")
        void pathShapedLiteralInRequestMaterial() throws Exception {
            String key = "properties.kQzWmXpLvBrTnHjDsYcF";
            assertFalse(scrubber.scrubJson("{\"request\": {\"headers\": {\"X-Custom\": \"" + key + "\"}}}").contains(key));
            assertFalse(scrubber.scrubJson("{\"request\": {\"queryParams\": {\"q\": \"" + key + "\"}}}").contains(key));
            assertUnchanged(behaviorWithValuePath("properties.trackingObj"));
        }

        @Test
        @DisplayName("containsCredential takes none of the export formatting exemptions")
        void containsCredentialTakesNoExemptions() {
            assertTrue(scrubber.containsCredential("{\"valuePath\": \"properties.trackingObj\"}"));
            assertTrue(scrubber.containsCredential("{\"authType\": \"OAUTH2_AUTHORIZATION_CODE\"}"));
            assertTrue(scrubber.containsCredential("{\"id\": \"googleWorkspaceAssistant\"}"));
        }

        @Test
        @DisplayName("an authType in a custom query parameter is judged, the connection field is not")
        void authTypeScopedToConnectionField() throws Exception {
            assertUnchanged("{\"authType\": \"OAUTH2_AUTHORIZATION_CODE\"}");

            String call = "{\"request\": {\"queryParams\": {\"authType\": \"" + HIGH_ENTROPY + "\"}}}";
            String scrubbed = scrubber.scrubJson(call);
            assertFalse(scrubbed.contains(HIGH_ENTROPY), scrubbed);

            String embedded = "{\"request\": {\"queryParams\": \"{\\\"authType\\\": \\\"" + HIGH_ENTROPY + "\\\"}\"}}";
            assertFalse(scrubber.scrubJson(embedded).contains(HIGH_ENTROPY));
        }
    }
}
