/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointDelivery;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReplaceOptions;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;

import java.util.Optional;

/**
 * MongoDB implementation of {@link IAuditCheckpointPublicationStore}: the
 * collection {@code audit_checkpoint_publications}, one document per sink and
 * checkpoint number ({@code _id} = {@code <sink>:<number>}).
 *
 * @since 6.8.0
 */
@ApplicationScoped
@DefaultBean
public class MongoAuditCheckpointPublicationStore implements IAuditCheckpointPublicationStore {

    static final String PUBLICATIONS = "audit_checkpoint_publications";

    private static final String F_ID = "_id";
    private static final String F_SINK = "sink";
    private static final String F_NUMBER = "number";
    private static final String F_HASH = "hash";
    private static final String F_DELIVERED = "deliveredAt";

    private final MongoCollection<Document> publications;

    @Inject
    public MongoAuditCheckpointPublicationStore(MongoDatabase database) {
        this.publications = database.getCollection(PUBLICATIONS);
        publications.createIndex(Indexes.compoundIndex(Indexes.ascending(F_SINK), Indexes.descending(F_NUMBER)),
                new IndexOptions().name("idx_publication_sink_number"));
    }

    @Override
    public Optional<AuditCheckpointDelivery> latest(String sink) {
        return Optional.ofNullable(publications.find(Filters.eq(F_SINK, sink)).sort(new Document(F_NUMBER, -1)).limit(1).first())
                .map(MongoAuditCheckpointPublicationStore::fromDocument);
    }

    @Override
    public Optional<AuditCheckpointDelivery> byNumber(String sink, long number) {
        return Optional.ofNullable(publications.find(Filters.eq(F_ID, id(sink, number))).first())
                .map(MongoAuditCheckpointPublicationStore::fromDocument);
    }

    @Override
    public void record(AuditCheckpointDelivery delivery) {
        Document doc = new Document(F_ID, id(delivery.sink(), delivery.number())).append(F_SINK, delivery.sink()).append(F_NUMBER, delivery.number())
                .append(F_HASH, delivery.hash()).append(F_DELIVERED, delivery.deliveredAt());
        publications.replaceOne(Filters.eq(F_ID, doc.get(F_ID)), doc, new ReplaceOptions().upsert(true));
    }

    @Override
    public void deleteAbove(String sink, long number) {
        publications.deleteMany(Filters.and(Filters.eq(F_SINK, sink), Filters.gt(F_NUMBER, number)));
    }

    private static String id(String sink, long number) {
        return sink + ":" + number;
    }

    private static AuditCheckpointDelivery fromDocument(Document doc) {
        return new AuditCheckpointDelivery(doc.getString(F_SINK), number(doc, F_NUMBER), doc.getString(F_HASH), number(doc, F_DELIVERED));
    }

    private static long number(Document doc, String field) {
        return doc.get(field) instanceof Number n ? n.longValue() : 0L;
    }
}
