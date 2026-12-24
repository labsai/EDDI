/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KnowledgeBaseAudienceTest {

    private final RagConfiguration mine = PersonalKnowledgeBases.ownedBy("alice");

    private void refused(String naming) {
        String reason = KnowledgeBaseAudience.ineligibility(mine);
        assertTrue(reason != null && reason.contains(naming), String.valueOf(reason));
    }

    @Test
    @DisplayName("an OWNER knowledge base may read its owner's OneDrive; an ordinary one may not")
    void personalSourceNeedsOwner() {
        assertNull(KnowledgeBaseAudience.ineligibility(mine));
        mine.setAudience(null);
        refused("drive 'me'");
        mine.setAudience(KnowledgeBaseAudience.AGENT_USERS);
        refused("drive 'me'");
        mine.setSources(null);
        assertNull(KnowledgeBaseAudience.ineligibility(mine));
    }

    @Test
    @DisplayName("an unknown audience is refused, and read as owner-only")
    void unknownAudience() {
        mine.setAudience("EVERYONE");
        refused("EVERYONE");
        assertTrue(KnowledgeBaseAudience.isOwnerOnly(mine));
    }

    @Test
    @DisplayName("nothing that puts the content where others can reach it")
    void storageStaysApart() {
        mine.setDocumentIndex(true);
        refused("document index");
        mine.setDocumentIndex(null);
        mine.setStoreNamespace("name");
        refused("storeNamespace");
        mine.setStoreNamespace("id");
        mine.setStoreType("pgvector");
        mine.setStoreParameters(Map.of("table", "shared"));
        refused("storeParameters.table");
    }

    @Test
    @DisplayName("no variable an editor could repoint; vault references are fine")
    void noVariables() {
        mine.setEmbeddingParameters(Map.of("apiKey", "${vault:openai-key}"));
        assertNull(KnowledgeBaseAudience.ineligibility(mine));
        mine.setEmbeddingParameters(Map.of("baseUrl", "${vars:embedding-url}"));
        refused("embeddingParameters.baseUrl");
        mine.setEmbeddingParameters(Map.of("baseUrl", "https://${vault:host}.${vars:domain}"));
        refused("embeddingParameters.baseUrl");
        mine.setEmbeddingParameters(null);
        mine.setStoreParameters(Map.of("host", "${eddivars:db}"));
        refused("storeParameters.host");
    }

    @Test
    @DisplayName("nor in the model every image is sent to for its caption")
    void noVariablesInTheCaptionModel() {
        PersonalKnowledgeBases.withImages(mine);
        assertNull(KnowledgeBaseAudience.ineligibility(mine));
        mine.getMultimodal().getCompanionText().setParameters(Map.of("baseUrl", "${vars:llm-url}"));
        refused("multimodal.companionText.parameters.baseUrl");
    }

    @Test
    @DisplayName("nobody owns a knowledge base without a recorded owner")
    void noOwner() {
        mine.setOwner(null);
        assertFalse(KnowledgeBaseAudience.isOwnedBy(mine, null));
        assertFalse(KnowledgeBaseAudience.isOwnedBy(mine, "alice"));
        mine.setOwner("");
        assertFalse(KnowledgeBaseAudience.isOwnedBy(mine, ""));
    }

    @Test
    @DisplayName("drive accepts only 'me', and not next to a site or a drive id")
    void driveField() {
        PersonalKnowledgeBases.oneDrive().validate();
        for (var wrong : List.<Consumer<IngestionSource.Microsoft365FilesSource>>of(
                f -> f.setDrive("bob@contoso.com"), f -> f.setSite("contoso.sharepoint.com:/sites/x"),
                f -> f.setDriveId("b!1"), f -> f.setDriveName("Documents"))) {
            IngestionSource source = PersonalKnowledgeBases.oneDrive();
            wrong.accept(source.getMicrosoft365Files());
            assertThrows(IllegalArgumentException.class, source::validate);
        }
    }
}
