/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.Objects;

/**
 * The org field of a MongoDB org collection (plan §8.1, §8.3).
 * <p>
 * Every store of an org collection routes its filters through {@link #filter}
 * and stamps every document it inserts or replaces with {@link #stamp}. Both
 * read the binding with {@link OrgContext#require()}: an unbound caller is
 * counted and named as a fallback in single mode and refused in multi mode,
 * whether or not a predicate is added.
 * <ul>
 * <li><b>Before the marker</b> ({@link OrgLayout#predicatesActive()} false)
 * {@link #filter} returns its argument unchanged, the same instance, so every
 * query is exactly what it was (plan §5.2).</li>
 * <li><b>From the marker on</b> it adds the strict equality
 * {@code orgId = <bound org>}.</li>
 * </ul>
 * {@link #stamp} always writes the field, overwriting any value the document
 * already carries: a caller-supplied {@code orgId} never survives (plan §8.1).
 * In-place updates ({@code $set}) do not stamp. A document written before Phase
 * 1 and only updated in place since keeps no {@code orgId} until the enablement
 * backfill (plan §5.3 step 1), which is what the backfill is for.
 */
public final class OrgCollections {

    /** The org field of every org collection. */
    public static final String ORG_ID_FIELD = "orgId";

    private OrgCollections() {
    }

    /**
     * {@code filter} limited to the bound org once the predicates are active;
     * otherwise {@code filter} itself.
     */
    public static Bson filter(Bson filter) {
        Objects.requireNonNull(filter, "filter");
        OrgId org = OrgContext.require();
        if (!OrgLayout.predicatesActive()) {
            return filter;
        }
        return Filters.and(Filters.eq(ORG_ID_FIELD, org.value()), filter);
    }

    /**
     * Sets {@code orgId} on {@code document} to the bound org, overwriting any
     * value it carries.
     *
     * @return {@code document}
     */
    public static Document stamp(Document document) {
        Objects.requireNonNull(document, "document");
        document.put(ORG_ID_FIELD, OrgContext.require().value());
        return document;
    }

    /**
     * {@code update} plus a {@code $set} of {@code orgId} to the bound org: the
     * stamp of an upsert, so a document it inserts carries the org (plan §8.1). On
     * an update of an existing document it sets the org the scoped filter already
     * matched, or, before the marker, stamps a document written before Phase 1.
     *
     * @param update
     *            an update document ({@code $set}, {@code $inc}, ...), not a
     *            pipeline
     */
    public static Bson stampUpdate(Bson update) {
        Objects.requireNonNull(update, "update");
        return Updates.combine(update, Updates.set(ORG_ID_FIELD, OrgContext.require().value()));
    }

    /**
     * {@link #stamp(Document)} for a document a codec encoded: the way a store
     * stamps a typed model (a record) that has no org field of its own.
     *
     * @return {@code document}
     */
    public static BsonDocument stamp(BsonDocument document) {
        Objects.requireNonNull(document, "document");
        document.put(ORG_ID_FIELD, new BsonString(OrgContext.require().value()));
        return document;
    }
}
