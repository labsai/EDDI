/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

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

    @Test
    @DisplayName("the server is part of the location, read as the factory reads it: an omitted, blank or zero-padded port is the same server")
    void serverIsPartOfTheLocation() {
        String omitted = KnowledgeBaseStorage.locationKey("0123456789abcdef01234567", pgvector(Map.of("host", "db1")));
        assertEquals(omitted, KnowledgeBaseStorage.locationKey("0123456789abcdef01234567", pgvector(Map.of("host", " db1 ", "port", "5432"))));
        assertEquals(omitted, KnowledgeBaseStorage.locationKey("0123456789abcdef01234567", pgvector(Map.of("host", "db1", "port", "05432"))));
        assertEquals(omitted, KnowledgeBaseStorage.locationKey("0123456789abcdef01234567", pgvector(Map.of("host", "db1", "port", ""))));
        assertNotEquals(omitted, KnowledgeBaseStorage.locationKey("0123456789abcdef01234567", pgvector(Map.of("host", "db2"))));
    }

    @Test
    @DisplayName("a database name keeps its whitespace: the factory passes it unchanged, so 'kb' and 'kb ' can be two databases")
    void databaseWhitespaceIsKept() {
        String plain = KnowledgeBaseStorage.locationKey("0123456789abcdef01234567", pgvector(Map.of("database", "kb")));
        assertNotEquals(plain, KnowledgeBaseStorage.locationKey("0123456789abcdef01234567", pgvector(Map.of("database", "kb "))));
        assertEquals(plain, KnowledgeBaseStorage.locationKey("0123456789abcdef01234567", pgvector(Map.of("database", "kb", "port", " 5432 "))));
    }

    @Test
    @DisplayName("MongoDB proxy credentials are left out, the proxy destination and other options are kept")
    void proxyCredentialsAreNotPartOfTheLocation() {
        assertEquals("mongodb://h/db?proxyHost=p&proxyPort=1080&w=majority",
                KnowledgeBaseStorage.withoutUserInfo("mongodb://h/db?proxyHost=p&proxyUsername=a&proxyPort=1080&PROXYPASSWORD=x&w=majority"));
        assertEquals("mongodb://h/db", KnowledgeBaseStorage.withoutUserInfo("mongodb://h/db?proxyUsername=a&proxyPassword=b"));
        assertEquals("mongodb://h/db?proxyHost=q", KnowledgeBaseStorage.withoutUserInfo("mongodb://h/db?proxyHost=q"));
        assertEquals("mongodb://h/db?w=majority",
                KnowledgeBaseStorage.withoutUserInfo("mongodb://h/db?w=majority;proxyPassword=secret"));
        assertEquals("mongodb://h/db?w=majority;proxyHost=p&proxyPort=1",
                KnowledgeBaseStorage.withoutUserInfo("mongodb://h/db?w=majority;proxyUsername=a;proxyHost=p&proxyPassword=x&proxyPort=1"));
    }

    private static RagConfiguration pgvector(Map<String, String> parameters) {
        RagConfiguration config = new RagConfiguration();
        config.setName("kb");
        config.setStoreType("pgvector");
        config.setStoreNamespace("id");
        config.setStoreParameters(parameters);
        return config;
    }
}
