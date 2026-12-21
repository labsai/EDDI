/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ids EDDI generates survive an export. A UUID scores over the entropy
 * threshold about half the time, so an export scrubbed a schedule's {@code id}
 * and, on PostgreSQL, its {@code persistentConversationId} to the placeholder.
 * <p>
 * The UUID below is one a live export scrubbed: it is judged secret-like by the
 * entropy heuristic on its own (asserted first), so the tests do not pass
 * merely because a value happened to score low.
 */
class SecretScrubberResourceIdTest {

    /** Scrubbed by a 6.8 export of a schedule, before the fix. */
    private static final String HIGH_SCORING_UUID = "5b6c3436-0c69-4748-a670-6703b0153ce3";

    private SecretScrubber scrubber;

    @BeforeEach
    void setUp() {
        scrubber = new SecretScrubber(new ObjectMapper());
    }

    @Test
    @DisplayName("the test UUID is judged secret-like when no id rule applies (guards against a vacuous test)")
    void uuidScoresAsSecretLikeOutsideAnIdField() {
        String scrubbed = scrubber.scrubJson("{\"note\":\"" + HIGH_SCORING_UUID + "\"}");
        assertTrue(scrubbed.contains(SecretScrubber.REDACTED), scrubbed);
    }

    @Test
    @DisplayName("a schedule's UUID id and its UUID persistentConversationId and agentId are exported as they are")
    void generatedIdsSurvive() {
        String json = "{\"id\":\"" + HIGH_SCORING_UUID + "\",\"name\":\"upg-checkback\",\"agentId\":\"" + HIGH_SCORING_UUID
                + "\",\"persistentConversationId\":\"" + HIGH_SCORING_UUID + "\",\"owner_id\":\"" + HIGH_SCORING_UUID + "\"}";
        String scrubbed = scrubber.scrubJson(json);
        assertFalse(scrubbed.contains(SecretScrubber.REDACTED), scrubbed);
        assertEquals(json, scrubbed);
    }

    @Test
    @DisplayName("an array under an id name inside a query-parameter map is judged as that parameter, not as a resource id")
    void idArrayInAQueryParamMapIsJudgedAsRequestData() {
        String scrubbed = scrubber.scrubJson("{\"customQueryParams\":{\"id\":[\"" + HIGH_SCORING_UUID + "\"]}}");
        assertTrue(scrubbed.contains(SecretScrubber.REDACTED), scrubbed);
        // The same array outside such a map is still the configuration's own id.
        String own = "{\"id\":[\"" + HIGH_SCORING_UUID + "\"]}";
        assertEquals(own, scrubber.scrubJson(own));
    }

    @Test
    @DisplayName("a MongoDB ObjectId in an id field survives")
    void objectIdSurvives() {
        // A value that scores over the entropy threshold (3.9 bits/char): the first
        // assertion is the control that it is scrubbed outside an id field, so the
        // second proves the ObjectId exemption and not a low score.
        String objectId = "5f3a9c1e7b2d48a06c9e1f37";
        String control = scrubber.scrubJson("{\"valid\":\"" + objectId + "\"}");
        assertTrue(control.contains(SecretScrubber.REDACTED), control);
        String json = "{\"id\":\"" + objectId + "\"}";
        assertEquals(json, scrubber.scrubJson(json));
    }

    @Test
    @DisplayName("a UUID in a credential-named field, a header, a query parameter or a non-id field is still scrubbed")
    void uuidElsewhereIsStillJudged() {
        assertTrue(scrubber.scrubJson("{\"apiKey\":\"" + HIGH_SCORING_UUID + "\"}").contains(SecretScrubber.REDACTED));
        assertTrue(scrubber.scrubJson("{\"headers\":{\"X-Request-Id\":\"" + HIGH_SCORING_UUID + "\"}}").contains(SecretScrubber.REDACTED));
        assertTrue(scrubber.scrubJson("{\"queryParams\":{\"id\":\"" + HIGH_SCORING_UUID + "\"}}").contains(SecretScrubber.REDACTED));
        assertTrue(scrubber.scrubJson("{\"valid\":\"" + HIGH_SCORING_UUID + "\"}").contains(SecretScrubber.REDACTED));
    }

    @Test
    @DisplayName("a random token that is not exactly a UUID or ObjectId is still judged in an id field")
    void nonIdShapedTokenInIdFieldIsStillJudged() {
        assertTrue(scrubber.scrubJson("{\"id\":\"kR9xQ2mL7zP4tW8vB3nY6cJ1\"}").contains(SecretScrubber.REDACTED));
        assertTrue(scrubber.scrubJson("{\"agentId\":\"" + HIGH_SCORING_UUID + "x\"}").contains(SecretScrubber.REDACTED));
    }

    @Test
    @DisplayName("an id-named field whose stem names a credential (AppRole secret_id, secretId, apiKeyId, tokenId) is still judged")
    void credentialStemIdsAreStillJudged() {
        for (String name : new String[]{"secret_id", "secretId", "SECRET-ID", "apiKeyId", "tokenId", "passwordId", "credentialId", "keyId"}) {
            String scrubbed = scrubber.scrubJson("{\"" + name + "\":\"" + HIGH_SCORING_UUID + "\"}");
            assertTrue(scrubbed.contains(SecretScrubber.REDACTED), name + " -> " + scrubbed);
        }
    }
}
