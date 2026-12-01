/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A URL's user and password are not part of a knowledge base's location: a
 * rotated credential does not move its vectors.
 */
class KnowledgeBaseStorageServerKeyTest {

    @Test
    @DisplayName("the user and password of a URL are left out, everything else is kept")
    void userInfoIsNotPartOfTheLocation() {
        assertEquals("mongodb://h1:27017,h2:27017/db?replicaSet=rs",
                KnowledgeBaseStorage.withoutUserInfo("mongodb://u:p%40ss@h1:27017,h2:27017/db?replicaSet=rs"));
        assertEquals("mongodb+srv://cluster0.example.net/?w=majority",
                KnowledgeBaseStorage.withoutUserInfo("mongodb+srv://app:secret@cluster0.example.net/?w=majority"));
        assertEquals("http://es:9200/path@x", KnowledgeBaseStorage.withoutUserInfo("http://es:9200/path@x"));
        assertEquals("http://es:9200?u=a@b", KnowledgeBaseStorage.withoutUserInfo("http://es:9200?u=a@b"));
        assertEquals("${vault:atlas}", KnowledgeBaseStorage.withoutUserInfo("${vault:atlas}"));
        assertEquals("localhost", KnowledgeBaseStorage.withoutUserInfo("localhost"));
    }
}
