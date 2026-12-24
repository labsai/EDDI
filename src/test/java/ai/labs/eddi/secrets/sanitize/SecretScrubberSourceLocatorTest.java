/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a knowledge base's sources read — folder paths, ids, filters — leaves an
 * export as written. The entropy heuristic took {@code Projects/Drafts} for a
 * key, and the import then refused the archive.
 */
class SecretScrubberSourceLocatorTest {

    private static final String KEY_LIKE = "AbCdEfGh" + "1234567890" + "XyZ";

    private final ObjectMapper mapper = new ObjectMapper();
    private final SecretScrubber scrubber = new SecretScrubber(mapper);

    private JsonNode scrub(String json) throws Exception {
        return mapper.readTree(scrubber.scrubJson(json));
    }

    @Test
    @DisplayName("folder paths, ids, filters and connection names of every source type survive")
    void sourceLocatorsSurvive() throws Exception {
        String json = """
                {"name": "kb", "sources": [
                  {"id": "3f2b9c1e-7a4d-4e8b-9c0f-1d2e3a4b5c6d", "name": "HR-Policies-2023-Q4", "type": "microsoft365Files", "microsoft365Files": {
                    "connection": "contoso-graph-files", "site": "contoso.sharepoint.com:/sites/Human-Resources",
                    "driveName": "PolicyDocuments", "driveId": "b!Xk9pQ2mL7zR4tVw8", "folders": [{"path": "Projects/Alpha", "label": "ProjectsAlphaTeam"}],
                    "excludeFolders": [{"path": "Projects/Drafts"}, {"id": "01ABCDEF2GHIJK3LMNOP"}]}},
                  {"id": "8c1d7e2f-6b5a-4c3d-8e9f-0a1b2c3d4e5f", "name": "two", "type": "googleDrive", "googleDrive": {
                    "connection": "google-workspace-docs", "sharedDriveId": "0AbCdEfGhIjKlUk9PVA", "folderIds": ["1a2B3c4D5e6F7g8H9i0J"],
                    "folders": [{"path": "Projects/Drafts"}], "excludeFolders": [{"id": "1Z9y8X7w6V5u4T3s2R1q"}],
                    "mimeTypes": ["application/vnd.google-apps.document"], "excludeNamePatterns": ["Entwurf-2026-geheim*"]}},
                  {"id": "s", "name": "three", "type": "web", "web": {"userAgent": "AcmeDocsCrawler/1.0", "startUrl": "https://docs.example.com", "pathPrefix": "/documentation/guides",
                    "excludePatterns": ["/documentation/archive-2024"]}},
                  {"id": "t", "name": "four", "type": "sitemap", "sitemap": {"userAgent": "AcmeDocsCrawler/1.0"}}]}
                """;
        assertEquals(mapper.readTree(json), scrub(json));
    }

    @Test
    @DisplayName("a credential by its shape is redacted there too, and one in a site URL as well")
    void shapesAreStillRedacted() throws Exception {
        String token = "ghp_" + "fixture".repeat(6);
        String scrubbed = scrubber.scrubJson("""
                {"sources": [{"id": "a", "microsoft365Files": {"site": "https://user:hunter2pass@contoso.sharepoint.com/sites/HR",
                  "folders": [{"path": "%s"}]}}]}
                """.formatted(token));
        assertFalse(scrubbed.contains(token), scrubbed);
        assertFalse(scrubbed.contains("hunter2pass"), scrubbed);
    }

    @Test
    @DisplayName("a credential named in a locator value's query is redacted, the path around it kept")
    void namedCredentialsAreStillRedacted() throws Exception {
        String secret = "tenant" + "Password";
        String scrubbed = scrubber.scrubJson("""
                {"sources": [{"id": "a", "web": {"pathPrefix": "/private?api_key=%s",
                  "excludePatterns": ["/a?client_secret=%s"]}}]}
                """.formatted(secret, secret));
        assertFalse(scrubbed.contains(secret), scrubbed);
        assertTrue(scrubbed.contains("/private?"), scrubbed);
    }

    @Test
    @DisplayName("the same names anywhere else are judged as before, and the strict view grants nothing")
    void onlyThere() throws Exception {
        String elsewhere = """
                {"httpCalls": [{"request": {"path": "%1$s"}}], "folders": [{"path": "%1$s"}],
                 "sources": [{"id": "a", "other": {"id": "%1$s"}}]}
                """.formatted(KEY_LIKE);
        assertFalse(scrubber.scrubJson(elsewhere).contains(KEY_LIKE));
        assertTrue(scrubber.containsCredential("{\"sources\": [{\"id\": \"" + KEY_LIKE + "\"}]}"));
    }
}
