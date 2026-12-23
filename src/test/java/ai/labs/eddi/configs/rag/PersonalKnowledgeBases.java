/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.MediaSourceSettings;
import ai.labs.eddi.configs.rag.model.MediaVectors;
import ai.labs.eddi.configs.rag.model.MultimodalSettings;
import ai.labs.eddi.configs.rag.model.RagConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Knowledge bases with audience {@code OWNER}, for tests. */
public final class PersonalKnowledgeBases {

    public static final String CONNECTION = "my-onedrive";
    public static final String SOURCE_ID = "src-me";

    private PersonalKnowledgeBases() {
    }

    public static IngestionSource oneDrive() {
        var files = new IngestionSource.Microsoft365FilesSource();
        files.setConnection(CONNECTION);
        files.setDrive(IngestionSource.Microsoft365FilesSource.OWN_DRIVE);
        var source = new IngestionSource();
        source.setId(SOURCE_ID);
        source.setName("my files");
        source.setType(IngestionSource.TYPE_MICROSOFT_365_FILES);
        source.setMicrosoft365Files(files);
        return source;
    }

    /** As stored; {@code owner} null for one as a client sends it. */
    public static RagConfiguration ownedBy(String owner) {
        var config = new RagConfiguration();
        config.setName("mine");
        config.setAudience(KnowledgeBaseAudience.OWNER);
        config.setOwner(owner);
        config.setStoreNamespace("id");
        config.setSources(new ArrayList<>(List.of(oneDrive())));
        return config;
    }

    /** Adds a source of uploaded files whose images are read and captioned. */
    public static RagConfiguration withImages(RagConfiguration config) {
        var companion = new MultimodalSettings.CompanionText();
        companion.setProvider("openai");
        companion.setParameters(Map.of("modelName", "gpt-4o-mini", "apiKey", "${vault:openai-key}"));
        var multimodal = new MultimodalSettings();
        multimodal.setEnabled(true);
        multimodal.setVectors(MediaVectors.of(MediaVectors.Mode.CAPTION));
        multimodal.setCompanionText(companion);
        config.setMultimodal(multimodal);

        var media = new MediaSourceSettings();
        media.setEnabled(true);
        media.setAcknowledgeProviderProcessing(true);
        media.setAcknowledgedBy("alice");
        media.setAcknowledgedAt("2026-12-23T00:00:00Z");
        var settings = new IngestionSource.IngestionSettings();
        settings.setMedia(media);
        var uploads = new IngestionSource();
        uploads.setId("src-uploads");
        uploads.setName("my pictures");
        uploads.setType(IngestionSource.TYPE_UPLOAD);
        uploads.setSettings(settings);
        config.getSources().add(uploads);
        return config;
    }

    public static MediaSourceSettings mediaOf(RagConfiguration config) {
        return config.findSource("src-uploads").getSettings().getMedia();
    }
}
