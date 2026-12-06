/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrgCollectionsTest {

    static final OrgId ACME = OrgId.of("acme");

    @BeforeEach
    void clearWarnedSites() {
        // capped and static: other test classes in the fork may have filled it
        OrgContext.resetWarnings();
    }

    @AfterEach
    void reset() {
        OrgContext.configure(OrgMode.SINGLE, OrgContextObserver.NONE);
        OrgLayout.reset();
    }

    @Test
    void beforeTheMarkerTheFilterIsReturnedUnchanged() throws Exception {
        Bson filter = Filters.eq("_id", "x");

        assertSame(filter, OrgContext.callAs(OrgId.DEFAULT, () -> OrgCollections.filter(filter)), "unread marker");
        assertSame(filter, OrgTestLayout.withMarker(OrgMarkerState.ABSENT,
                () -> OrgContext.callAs(OrgId.DEFAULT, () -> OrgCollections.filter(filter))), "ABSENT marker");
    }

    @Test
    void fromTheMarkerOnTheFilterIsLimitedToTheBoundOrg() throws Exception {
        Bson filter = Filters.eq("_id", "x");

        for (OrgMarkerState state : List.of(OrgMarkerState.SWITCHING, OrgMarkerState.ENABLED)) {
            Bson scoped = OrgTestLayout.withMarker(state, () -> OrgContext.callAs(OrgId.DEFAULT, () -> OrgCollections.filter(filter)));

            assertEquals(BsonDocument.parse("{\"$and\": [{\"orgId\": \"default\"}, {\"_id\": \"x\"}]}"), scoped.toBsonDocument(),
                    state.name());
        }
    }

    @Test
    void multiModeIsStrictEvenBeforeTheMarkerIsRead() throws Exception {
        // Multi mode only starts on an ENABLED marker, so an unread one fails closed.
        Bson scoped = OrgTestLayout.inMultiMode(() -> OrgContext.callAs(ACME, () -> OrgCollections.filter(new Document())));

        assertEquals(BsonDocument.parse("{\"$and\": [{\"orgId\": \"acme\"}, {}]}"), scoped.toBsonDocument());
    }

    @Test
    void anUpsertStampSetsTheBoundOrgAlongsideTheUpdate() throws Exception {
        Bson update = OrgTestLayout.inMultiMode(() -> OrgContext.callAs(ACME, () -> OrgCollections.stampUpdate(Updates.inc("n", 1))));

        var rendered = update.toBsonDocument();
        assertEquals("acme", rendered.getDocument("$set").getString("orgId").getValue());
        assertEquals(1, rendered.getDocument("$inc").getInt32("n").getValue());
    }

    @Test
    void stampOverwritesACallerSuppliedOrg() throws Exception {
        Document document = new Document("name", "n").append("orgId", "beta");

        Document stamped = OrgTestLayout.inMultiMode(() -> OrgContext.callAs(ACME, () -> OrgCollections.stamp(document)));

        assertSame(document, stamped);
        assertEquals("acme", document.getString("orgId"));
    }

    @Test
    void singleModeStampsTheDefaultOrgBeforeTheMarker() throws Exception {
        Document document = OrgContext.callAs(OrgId.DEFAULT, () -> OrgCollections.stamp(new Document()));

        assertEquals("default", document.get("orgId"));
    }

    @Test
    void anUnboundCallerIsNamedAsAFallbackEvenWithoutAPredicate() {
        AtomicReference<Bson> filter = new AtomicReference<>();

        List<String> fallbacks = OrgTestRequests.fallbacksDuring(() -> {
            filter.set(OrgCollections.filter(new Document()));
            OrgCollections.stamp(new Document());
        });

        assertEquals(new Document(), filter.get());
        assertEquals(1, fallbacks.stream().distinct().count(), "one site: " + fallbacks);
        assertTrue(fallbacks.get(0).contains("OrgCollectionsTest"), "the caller is named, not the helper: " + fallbacks);
    }

    @Test
    void multiModeRefusesAnUnboundCaller() throws Exception {
        OrgTestLayout.inMultiMode(() -> {
            assertThrows(OrgContextMissingException.class, () -> OrgCollections.filter(new Document()));
            assertThrows(OrgContextMissingException.class, () -> OrgCollections.stamp(new Document()));
            return null;
        });
    }

    @Test
    void thePlatformScopeIsRefusedWithoutANestedOrgBinding() {
        assertThrows(OrgContextMissingException.class,
                () -> OrgScope.platform("test", () -> OrgCollections.stamp(new Document())));
    }
}
