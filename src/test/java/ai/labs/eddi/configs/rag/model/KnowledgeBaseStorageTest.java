/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("KnowledgeBaseStorage — where a knowledge base's vectors live")
class KnowledgeBaseStorageTest {

    private static final String ID_A = "65f0aa11bb22cc33dd44ee55";
    private static final String ID_B = "65f0aa11bb22cc33dd44ee66";

    private static RagConfiguration kb(String name, String storeType, String namespace) {
        var config = new RagConfiguration();
        config.setName(name);
        config.setStoreType(storeType);
        config.setStoreNamespace(namespace);
        return config;
    }

    @Nested
    @DisplayName("the 6.5.0 name layout is reproduced exactly, so upgraded knowledge bases keep their data")
    class Legacy {

        /**
         * The expected values are what 6.5.0's EmbeddingStoreFactory produced for the
         * same name — each store type sanitised differently, and Atlas not at all.
         */
        @ParameterizedTest
        @CsvSource({
                "pgvector,      Product Docs!, eddi_kb_product_docs_",
                "mongodb-atlas, Product Docs!, eddi_kb_Product Docs!",
                "elasticsearch, Product Docs!, eddi_kb_product_docs_",
                "qdrant,        Product Docs!, eddi_kb_product_docs",
                "chroma,        Product Docs!, eddi_kb_product_docs"
        })
        void defaultNamesMatch650(String storeType, String name, String expected) {
            assertEquals(expected, KnowledgeBaseStorage.physicalName(ID_A, kb(name, storeType, null)));
            assertEquals(expected, KnowledgeBaseStorage.physicalName(ID_A, kb(name, storeType, "name")));
        }

        @Test
        void pgvectorNameIsTruncatedTo63() {
            String name = "x".repeat(100);
            assertEquals(63, KnowledgeBaseStorage.physicalName(ID_A, kb(name, "pgvector", null)).length());
        }

        @Test
        @DisplayName("chunks are tagged with the name and retrieval is not filtered — 6.5.0 chunks carry no id")
        void tagsWithTheNameAndDoesNotFilter() {
            var config = kb("alpha", "pgvector", null);
            assertEquals("alpha", KnowledgeBaseStorage.chunkKbId(ID_A, config));
            assertFalse(KnowledgeBaseStorage.filtersRetrieval(config));
        }

        @Test
        void aNamelessLegacyKnowledgeBaseCannotBeAddressed() {
            assertThrows(IllegalArgumentException.class, () -> KnowledgeBaseStorage.physicalName(ID_A, kb(" ", "pgvector", null)));
            assertThrows(IllegalArgumentException.class, () -> KnowledgeBaseStorage.chunkKbId(ID_A, kb(null, "in-memory", null)));
        }
    }

    @Nested
    @DisplayName("the per-id layout")
    class ById {

        @Test
        @DisplayName("two knowledge bases with one name get two locations")
        void sameNameDifferentIdsDoNotCollide() {
            String a = KnowledgeBaseStorage.physicalName(ID_A, kb("alpha", "pgvector", "id"));
            String b = KnowledgeBaseStorage.physicalName(ID_B, kb("alpha", "pgvector", "id"));

            assertNotEquals(a, b);
            assertEquals("eddi_kbid_" + ID_A, a);
        }

        @Test
        @DisplayName("an id-layout location can never equal a name-layout one, whatever the name")
        void idLocationsCannotCollideWithLegacyOnes() {
            // A legacy knowledge base named like an id-layout location still maps under
            // "eddi_kb_", never under "eddi_kbid_".
            String legacy = KnowledgeBaseStorage.physicalName(ID_B, kb("id_" + ID_A, "pgvector", null));
            assertNotEquals(KnowledgeBaseStorage.physicalName(ID_A, kb("x", "pgvector", "id")), legacy);
        }

        @Test
        @DisplayName("renaming does not move the store")
        void renamingKeepsTheLocation() {
            assertEquals(KnowledgeBaseStorage.locationKey(ID_A, kb("alpha", "qdrant", "id")),
                    KnowledgeBaseStorage.locationKey(ID_A, kb("renamed", "qdrant", "id")));
            assertNotEquals(KnowledgeBaseStorage.locationKey(ID_A, kb("alpha", "qdrant", null)),
                    KnowledgeBaseStorage.locationKey(ID_A, kb("renamed", "qdrant", null)));
        }

        @Test
        void tagsWithTheIdAndFilters() {
            var config = kb("alpha", "in-memory", "id");
            assertEquals(ID_A, KnowledgeBaseStorage.chunkKbId(ID_A, config));
            assertTrue(KnowledgeBaseStorage.filtersRetrieval(config));
            assertNull(KnowledgeBaseStorage.physicalName(ID_A, config), "in-memory has no physical name");
        }

        @Test
        void requiresAnId() {
            assertThrows(IllegalArgumentException.class, () -> KnowledgeBaseStorage.chunkKbId(null, kb("a", "pgvector", "id")));
        }
    }

    @Nested
    @DisplayName("explicit locations")
    class Explicit {

        @Test
        void explicitNameWins() {
            var config = kb("alpha", "pgvector", "id");
            config.setStoreParameters(Map.of("table", "docs"));
            assertEquals("docs", KnowledgeBaseStorage.physicalName(ID_A, config));
            assertEquals("docs", KnowledgeBaseStorage.explicitPhysicalName(config));
        }

        @Test
        @DisplayName("the parameter that names the location differs by store")
        void parameterPerStore() {
            assertEquals("table", KnowledgeBaseStorage.physicalNameParameter("pgvector"));
            assertEquals("collectionName", KnowledgeBaseStorage.physicalNameParameter("mongodb-atlas"));
            assertEquals("indexName", KnowledgeBaseStorage.physicalNameParameter("elasticsearch"));
            assertNull(KnowledgeBaseStorage.physicalNameParameter("in-memory"));
        }

        @Test
        void reservedPrefix() {
            assertTrue(KnowledgeBaseStorage.isReservedName("eddi_kb_alpha"));
            assertTrue(KnowledgeBaseStorage.isReservedName(" EDDI_KBID_x"));
            assertFalse(KnowledgeBaseStorage.isReservedName("team_docs"));
        }

        @Test
        @DisplayName("a schema-qualified or mixed-case spelling of a reserved name is reserved too")
        void reservedNameSpellings() {
            assertTrue(KnowledgeBaseStorage.isReservedName("public.eddi_kb_alpha"));
            assertTrue(KnowledgeBaseStorage.isReservedName("PUBLIC.Eddi_KB_alpha"));
            assertTrue(KnowledgeBaseStorage.isReservedName("other_schema.eddi_kbid_" + ID_A));
            assertFalse(KnowledgeBaseStorage.isReservedName("my_eddi_kb"));
        }

        @Test
        @DisplayName("only a plain, optionally schema-qualified identifier is a pgvector table")
        void plainPgIdentifier() {
            assertTrue(KnowledgeBaseStorage.isPlainPgIdentifier("team_docs"));
            assertTrue(KnowledgeBaseStorage.isPlainPgIdentifier("rag.team_docs"));
            assertFalse(KnowledgeBaseStorage.isPlainPgIdentifier("\"eddi_kb_alpha\""));
            assertFalse(KnowledgeBaseStorage.isPlainPgIdentifier("team docs"));
            assertFalse(KnowledgeBaseStorage.isPlainPgIdentifier("t; DROP TABLE x"));
            assertFalse(KnowledgeBaseStorage.isPlainPgIdentifier("/**/eddi_kb_alpha"));
            assertFalse(KnowledgeBaseStorage.isPlainPgIdentifier("a.b.c"));
        }

        @Test
        @DisplayName("the public schema and the bare table name collide; other schemas and stores do not")
        void collisionKeyIgnoresTheDefaultSchemaAndCase() {
            var pg = kb("a", "pgvector", "id");
            assertEquals(KnowledgeBaseStorage.collisionKey(pg, "team_docs"), KnowledgeBaseStorage.collisionKey(pg, "PUBLIC.Team_Docs"));
            assertNotEquals(KnowledgeBaseStorage.collisionKey(pg, "team_docs"), KnowledgeBaseStorage.collisionKey(pg, "other.team_docs"));
            assertNotEquals(KnowledgeBaseStorage.collisionKey(pg, "team_docs"),
                    KnowledgeBaseStorage.collisionKey(kb("a", "qdrant", "id"), "team_docs"));
        }

        @Test
        @DisplayName("Atlas needs a declared filter field, so a default collection is not filtered; an explicit one is")
        void atlasFiltersOnlyAnExplicitCollection() {
            var atlas = kb("alpha", "mongodb-atlas", "id");
            assertFalse(KnowledgeBaseStorage.filtersRetrieval(atlas));
            atlas.setStoreParameters(Map.of("collectionName", "shared"));
            assertTrue(KnowledgeBaseStorage.filtersRetrieval(atlas));
            assertTrue(KnowledgeBaseStorage.filtersRetrieval(kb("alpha", "qdrant", "id")));
        }
    }

    @Test
    @DisplayName("5432 and 05432 open the same pgvector server, so they are one vector-space location; another port is not")
    void spellingsOfOnePortAreOneLocation() {
        var plain = kb("a", "pgvector", "id");
        plain.setStoreParameters(Map.of("table", "shared", "port", "5432"));
        var padded = kb("b", "pgvector", "id");
        padded.setStoreParameters(Map.of("table", "shared", "port", "05432"));
        var other = kb("c", "pgvector", "id");
        other.setStoreParameters(Map.of("table", "shared", "port", "5433"));
        var defaulted = kb("d", "pgvector", "id");
        defaulted.setStoreParameters(Map.of("table", "shared"));

        assertEquals(KnowledgeBaseStorage.vectorSpaceLocation(ID_A, plain), KnowledgeBaseStorage.vectorSpaceLocation(ID_A, padded));
        assertEquals(KnowledgeBaseStorage.vectorSpaceLocation(ID_A, plain), KnowledgeBaseStorage.vectorSpaceLocation(ID_A, defaulted));
        assertNotEquals(KnowledgeBaseStorage.vectorSpaceLocation(ID_A, plain), KnowledgeBaseStorage.vectorSpaceLocation(ID_A, other));
    }

    @Test
    @DisplayName("DB.example.test and db.example.test are one pgvector server: one address, while the stored-record location keeps the host as spelled; another database is not")
    void hostNameCaseIsNotPartOfTheAddress() {
        var upper = kb("a", "pgvector", "id");
        upper.setStoreParameters(Map.of("table", "shared", "host", "DB.example.test"));
        var lower = kb("b", "pgvector", "id");
        lower.setStoreParameters(Map.of("table", "shared", "host", "db.example.test"));
        var otherDatabase = kb("c", "pgvector", "id");
        otherDatabase.setStoreParameters(Map.of("table", "shared", "host", "db.example.test", "database", "other"));

        assertNotEquals(KnowledgeBaseStorage.vectorSpaceLocation(ID_A, upper), KnowledgeBaseStorage.vectorSpaceLocation(ID_A, lower),
                "stored size records keep the host as it was written");
        assertEquals(KnowledgeBaseStorage.vectorSpaceAddress(ID_A, upper), KnowledgeBaseStorage.vectorSpaceAddress(ID_A, lower));
        assertNotEquals(KnowledgeBaseStorage.vectorSpaceAddress(ID_A, lower), KnowledgeBaseStorage.vectorSpaceAddress(ID_A, otherDatabase));
    }

    @Test
    @DisplayName("compressed and expanded spellings of one IPv6 host are one address, the stored-record location keeps the host as written, and another address is not")
    void ipv6SpellingsAreOneAddress() {
        var compressed = kb("a", "pgvector", "id");
        compressed.setStoreParameters(Map.of("table", "shared", "host", "2600:1f18:abcd:1::10"));
        var expanded = kb("b", "pgvector", "id");
        expanded.setStoreParameters(Map.of("table", "shared", "host", "[2600:1F18:ABCD:1:0:0:0:10]"));
        var other = kb("c", "pgvector", "id");
        other.setStoreParameters(Map.of("table", "shared", "host", "2600:1f18:abcd:1::11"));

        assertEquals(KnowledgeBaseStorage.vectorSpaceAddress(ID_A, compressed), KnowledgeBaseStorage.vectorSpaceAddress(ID_A, expanded));
        assertNotEquals(KnowledgeBaseStorage.vectorSpaceAddress(ID_A, compressed), KnowledgeBaseStorage.vectorSpaceAddress(ID_A, other));
        assertNotEquals(KnowledgeBaseStorage.vectorSpaceLocation(ID_A, compressed), KnowledgeBaseStorage.vectorSpaceLocation(ID_A, expanded),
                "stored records keep the host as it was written");
        assertEquals("db.example.test", KnowledgeBaseStorage.canonicalIpv6("db.example.test"), "a name is never looked up");
    }

    @Test
    @DisplayName("spellings of one server URL, and a trailing dot on a host, are one address; another port or host is not")
    void serverUrlSpellingsAreOneAddress() {
        var es = kb("a", "elasticsearch", "id");
        es.setStoreParameters(Map.of("serverUrl", "http://ES:9200", "indexName", "docs"));
        var respelled = kb("b", "elasticsearch", "id");
        respelled.setStoreParameters(Map.of("serverUrl", "http://es:9200/", "indexName", "docs"));
        var withLogin = kb("c", "elasticsearch", "id");
        withLogin.setStoreParameters(Map.of("serverUrl", "http://svc:pw@es.:9200", "indexName", "docs"));
        var otherPort = kb("d", "elasticsearch", "id");
        otherPort.setStoreParameters(Map.of("serverUrl", "http://es:9201", "indexName", "docs"));
        var implicitPort = kb("e", "elasticsearch", "id");
        implicitPort.setStoreParameters(Map.of("serverUrl", "http://es", "indexName", "docs"));

        var address = KnowledgeBaseStorage.vectorSpaceAddress(ID_A, es);
        assertEquals(address, KnowledgeBaseStorage.vectorSpaceAddress(ID_A, respelled));
        assertEquals(address, KnowledgeBaseStorage.vectorSpaceAddress(ID_A, withLogin));
        assertNotEquals(address, KnowledgeBaseStorage.vectorSpaceAddress(ID_A, otherPort));
        assertNotEquals(address, KnowledgeBaseStorage.vectorSpaceAddress(ID_A, implicitPort), "http://es is port 80, not 9200");
        assertFalse(address.server().contains("svc") || KnowledgeBaseStorage.vectorSpaceAddress(ID_A, withLogin).server().contains("pw"),
                "the login is not part of the address");

        var dotted = kb("f", "pgvector", "id");
        dotted.setStoreParameters(Map.of("table", "shared", "host", "db.example.test."));
        var plain = kb("g", "pgvector", "id");
        plain.setStoreParameters(Map.of("table", "shared", "host", "db.example.test"));
        assertEquals(KnowledgeBaseStorage.vectorSpaceAddress(ID_A, dotted), KnowledgeBaseStorage.vectorSpaceAddress(ID_A, plain));
    }

    @Test
    @DisplayName("an Atlas connection string that lists the same hosts in another order is one address")
    void atlasHostOrderIsNotPartOfTheAddress() {
        var first = kb("a", "mongodb-atlas", "id");
        first.setStoreParameters(Map.of("connectionString", "mongodb://u:p@h1:27017,h2:27017,h3:27017/?replicaSet=rs", "collectionName", "facts"));
        var reordered = kb("b", "mongodb-atlas", "id");
        reordered.setStoreParameters(Map.of("connectionString", "mongodb://H3:27017,h1:27017,h2:27017", "collectionName", "facts"));
        var otherCluster = kb("c", "mongodb-atlas", "id");
        otherCluster.setStoreParameters(Map.of("connectionString", "mongodb://h1:27017,h2:27017", "collectionName", "facts"));

        assertEquals(KnowledgeBaseStorage.vectorSpaceAddress(ID_A, first), KnowledgeBaseStorage.vectorSpaceAddress(ID_A, reordered));
        assertNotEquals(KnowledgeBaseStorage.vectorSpaceAddress(ID_A, first), KnowledgeBaseStorage.vectorSpaceAddress(ID_A, otherCluster));
    }

    @Test
    @DisplayName("a mongodb:// host with and without the default port, and an IPv6 host with and without brackets, are one address")
    void defaultPortAndIpv6BracketsAreOneAddress() {
        var bare = kb("a", "mongodb-atlas", "id");
        bare.setStoreParameters(Map.of("connectionString", "mongodb://db.example.test", "collectionName", "facts"));
        var explicit = kb("b", "mongodb-atlas", "id");
        explicit.setStoreParameters(Map.of("connectionString", "mongodb://db.example.test:27017", "collectionName", "facts"));
        var otherPort = kb("c", "mongodb-atlas", "id");
        otherPort.setStoreParameters(Map.of("connectionString", "mongodb://db.example.test:27018", "collectionName", "facts"));
        assertEquals(KnowledgeBaseStorage.vectorSpaceAddress(ID_A, bare), KnowledgeBaseStorage.vectorSpaceAddress(ID_A, explicit));
        assertNotEquals(KnowledgeBaseStorage.vectorSpaceAddress(ID_A, bare), KnowledgeBaseStorage.vectorSpaceAddress(ID_A, otherPort));

        var bracketed = kb("d", "pgvector", "id");
        bracketed.setStoreParameters(Map.of("table", "shared", "host", "[2001:db8::1]"));
        var unbracketed = kb("e", "pgvector", "id");
        unbracketed.setStoreParameters(Map.of("table", "shared", "host", "2001:db8::1"));
        assertEquals(KnowledgeBaseStorage.vectorSpaceAddress(ID_A, bracketed), KnowledgeBaseStorage.vectorSpaceAddress(ID_A, unbracketed));
    }

    @Test
    @DisplayName("Atlas collections are case-sensitive, so Facts and facts are two vector-space locations; pgvector tables fold")
    void atlasCollectionCaseIsKept() {
        var upper = kb("a", "mongodb-atlas", "id");
        upper.setStoreParameters(Map.of("connectionString", "mongodb+srv://cluster.example.net", "collectionName", "Facts"));
        var lower = kb("b", "mongodb-atlas", "id");
        lower.setStoreParameters(Map.of("connectionString", "mongodb+srv://cluster.example.net", "collectionName", "facts"));
        var upperTable = kb("c", "pgvector", "id");
        upperTable.setStoreParameters(Map.of("table", "Facts"));
        var lowerTable = kb("d", "pgvector", "id");
        lowerTable.setStoreParameters(Map.of("table", "facts"));

        assertNotEquals(KnowledgeBaseStorage.vectorSpaceLocation(ID_A, upper), KnowledgeBaseStorage.vectorSpaceLocation(ID_A, lower));
        assertEquals(KnowledgeBaseStorage.vectorSpaceLocation(ID_A, upperTable), KnowledgeBaseStorage.vectorSpaceLocation(ID_A, lowerTable));
        // The collision check keeps folding: a false match there only asks for EDIT on
        // both.
        assertEquals(KnowledgeBaseStorage.collisionKey(upper, "Facts"), KnowledgeBaseStorage.collisionKey(lower, "facts"));
    }
}
