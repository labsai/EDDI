/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;

import java.util.ArrayList;
import java.util.List;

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
}
