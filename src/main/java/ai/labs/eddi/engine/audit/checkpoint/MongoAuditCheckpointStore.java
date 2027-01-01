/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.BsonType;
import org.bson.BsonValue;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * MongoDB implementation of {@link IAuditCheckpointStore}: collections
 * {@code audit_checkpoints} (one document per checkpoint, {@code _id} is the
 * checkpoint number) and {@code audit_checkpoint_leaves} (one document per
 * leaf, so a checkpoint of any size stays clear of the 16 MB document limit).
 *
 * @since 6.8.0
 */
@ApplicationScoped
@DefaultBean
public class MongoAuditCheckpointStore implements IAuditCheckpointStore {

    static final String CHECKPOINTS = "audit_checkpoints";
    static final String LEAVES = "audit_checkpoint_leaves";

    private static final String F_ID = "_id";
    private static final String F_CHECKPOINT_ID = "checkpointId";
    private static final String F_PREVIOUS = "previousHash";
    private static final String F_FROM = "fromInclusive";
    private static final String F_TO = "toExclusive";
    private static final String F_LEAF_COUNT = "leafCount";
    private static final String F_ROOT = "merkleRoot";
    private static final String F_CREATED = "createdAt";
    private static final String F_KEY_VERSION = "keyVersion";
    private static final String F_KEY_ID = "keyId";
    private static final String F_ALGORITHM = "algorithm";
    private static final String F_SIGNATURE = "signature";
    private static final String F_FORMAT = "format";

    private static final String L_INDEX = "index";
    private static final String L_ENTRY_ID = "entryId";
    private static final String L_LEAF_HASH = "leafHash";
    private static final String L_SIGNATURE_DIGEST = "signatureDigest";

    /** MongoDB's {@code E11000 duplicate key} error code. */
    private static final int DUPLICATE_KEY_ERROR = 11000;

    /**
     * A row of the chain: its {@code _id} is a number, 0 or higher. MongoDB accepts
     * any type as {@code _id} and sorts a string above every number, so without the
     * type test a hand-written row with a text id would be read as the newest
     * checkpoint. A comparison with a number alone is not enough either: the sort
     * that finds the newest row has to be restricted too. The type is an integer
     * one: a fractional {@code _id} such as 0.5 compares like a number but reads
     * back truncated, as another checkpoint's number.
     */
    private static final Bson IN_CHAIN = Filters.and(integral(F_ID), Filters.gte(F_ID, 0L));

    /**
     * A leaf row at a position a checkpoint can sign: an integer index of 0 or
     * more. A fractional index such as 0.5 passes a comparison with 0 but reads
     * back truncated, as the position of a signed leaf.
     */
    private static final Bson SIGNABLE_INDEX = Filters.and(integral(L_INDEX), Filters.gte(L_INDEX, 0L));

    /**
     * A scalar integer. {@code $type} also matches an array that merely contains an
     * integer, which the readers would then cast to a number whole; the array
     * itself is excluded.
     */
    private static Bson integral(String field) {
        return Filters.and(Filters.or(Filters.type(field, "int"), Filters.type(field, "long")), Filters.not(Filters.type(field, "array")));
    }

    private final MongoCollection<Document> checkpoints;
    private final MongoCollection<Document> leaves;

    @Inject
    public MongoAuditCheckpointStore(MongoDatabase database) {
        this.checkpoints = database.getCollection(CHECKPOINTS);
        this.leaves = database.getCollection(LEAVES);
        checkpoints.createIndex(Indexes.ascending(F_CHECKPOINT_ID), new IndexOptions().name("idx_checkpoint_id").unique(true));
        leaves.createIndex(Indexes.compoundIndex(Indexes.ascending(F_CHECKPOINT_ID), Indexes.ascending(L_INDEX)),
                new IndexOptions().name("idx_leaf_checkpoint_index").unique(true));
        leaves.createIndex(Indexes.ascending(L_ENTRY_ID), new IndexOptions().name("idx_leaf_entry"));
    }

    @Override
    public Optional<AuditCheckpoint> latest() {
        return Optional.ofNullable(checkpoints.find(IN_CHAIN).sort(new Document(F_ID, -1)).limit(1).first())
                .map(MongoAuditCheckpointStore::fromDocument);
    }

    @Override
    public Optional<AuditCheckpoint> byNumber(long number) {
        return Optional.ofNullable(checkpoints.find(Filters.eq(F_ID, number)).first()).map(MongoAuditCheckpointStore::fromDocument);
    }

    @Override
    public List<AuditCheckpoint> list(int skip, int limit) {
        List<AuditCheckpoint> result = new ArrayList<>();
        for (Document doc : checkpoints.find(IN_CHAIN).sort(new Document(F_ID, -1)).skip(Math.max(0, skip)).limit(Math.max(1, limit))) {
            result.add(fromDocument(doc));
        }
        return result;
    }

    @Override
    public List<AuditCheckpoint> range(long fromNumber, int limit) {
        List<AuditCheckpoint> result = new ArrayList<>();
        for (Document doc : checkpoints.find(Filters.and(IN_CHAIN, Filters.gte(F_ID, fromNumber))).sort(new Document(F_ID, 1))
                .limit(Math.max(1, limit))) {
            result.add(fromDocument(doc));
        }
        return result;
    }

    @Override
    public long count() {
        return checkpoints.countDocuments(IN_CHAIN);
    }

    @Override
    public void insertLeaves(List<AuditCheckpointLeaf> batch) {
        if (batch.isEmpty()) {
            return;
        }
        List<Document> documents = new ArrayList<>(batch.size());
        for (AuditCheckpointLeaf leaf : batch) {
            Document doc = new Document(F_ID, leaf.checkpointId() + ":" + leaf.index()).append(F_CHECKPOINT_ID, leaf.checkpointId())
                    .append(L_INDEX, leaf.index()).append(L_ENTRY_ID, leaf.entryId()).append(L_LEAF_HASH, leaf.leafHash());
            if (leaf.signatureDigest() != null) {
                doc.append(L_SIGNATURE_DIGEST, leaf.signatureDigest());
            }
            documents.add(doc);
        }
        try {
            leaves.insertMany(documents);
        } catch (MongoBulkWriteException e) {
            // Never tolerated, duplicates included: an attempt writes each of its leaves
            // once under an id nobody else uses, so any error means the leaf set is not
            // what the root was computed from.
            throw new IllegalStateException("Could not store checkpoint leaves", e);
        }
    }

    @Override
    public boolean commit(AuditCheckpoint checkpoint) {
        try {
            checkpoints.insertOne(toDocument(checkpoint));
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCode() == DUPLICATE_KEY_ERROR) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public void deleteLeaves(String checkpointId) {
        if (checkpoints.find(Filters.eq(F_CHECKPOINT_ID, checkpointId)).first() != null) {
            return;
        }
        leaves.deleteMany(Filters.eq(F_CHECKPOINT_ID, checkpointId));
    }

    @Override
    public List<AuditCheckpointLeaf> leaves(String checkpointId, long skip, int limit) {
        List<AuditCheckpointLeaf> result = new ArrayList<>();
        // A range on the index position, not skip(): reading a large checkpoint page by
        // page must not rescan the leaves before each page.
        var rows = leaves.find(Filters.and(Filters.eq(F_CHECKPOINT_ID, checkpointId), integral(L_INDEX), Filters.gte(L_INDEX, Math.max(0L, skip))))
                .sort(new Document(L_INDEX, 1)).limit(Math.max(1, limit));
        for (Document doc : rows) {
            result.add(new AuditCheckpointLeaf(doc.getString(F_CHECKPOINT_ID), ((Number) doc.get(L_INDEX)).longValue(), doc.getString(L_ENTRY_ID),
                    doc.getString(L_LEAF_HASH), doc.getString(L_SIGNATURE_DIGEST)));
        }
        return result;
    }

    @Override
    public Map<String, Set<Long>> coveringCheckpoints(Collection<String> entryIds) {
        Map<String, Set<Long>> covering = new LinkedHashMap<>();
        if (entryIds == null || entryIds.isEmpty()) {
            return covering;
        }
        // Leaf rows at a negative or fractional position are never signed; the upper
        // bound needs the
        // checkpoint's leaf count and is applied below.
        Map<String, List<Document>> leavesByCheckpoint = new LinkedHashMap<>();
        for (Document doc : leaves.find(Filters.and(Filters.in(L_ENTRY_ID, new ArrayList<>(entryIds)), SIGNABLE_INDEX,
                Filters.type(F_CHECKPOINT_ID, BsonType.STRING), Filters.type(L_ENTRY_ID, BsonType.STRING)))
                .projection(new Document(L_ENTRY_ID, 1).append(F_CHECKPOINT_ID, 1).append(L_INDEX, 1))) {
            leavesByCheckpoint.computeIfAbsent(doc.getString(F_CHECKPOINT_ID), k -> new ArrayList<>()).add(doc);
        }
        if (leavesByCheckpoint.isEmpty()) {
            return covering;
        }
        // Only a committed row inside the chain, and only at the positions it signs.
        for (Document checkpoint : checkpoints.find(Filters.and(IN_CHAIN, Filters.in(F_CHECKPOINT_ID, new ArrayList<>(leavesByCheckpoint.keySet()))))
                .projection(new Document(F_CHECKPOINT_ID, 1).append(F_LEAF_COUNT, 1))) {
            long leafCount = number(checkpoint, F_LEAF_COUNT);
            for (Document leaf : leavesByCheckpoint.get(checkpoint.getString(F_CHECKPOINT_ID))) {
                if (number(leaf, L_INDEX) < leafCount) {
                    covering.computeIfAbsent(leaf.getString(L_ENTRY_ID), k -> new HashSet<>()).add(number(checkpoint, F_ID));
                }
            }
        }
        return covering;
    }

    @Override
    public long strayLeafCount(String checkpointId, long leafCount) {
        return leaves.countDocuments(
                Filters.and(Filters.eq(F_CHECKPOINT_ID, checkpointId),
                        Filters.or(Filters.nor(integral(L_INDEX)), Filters.lt(L_INDEX, 0L), Filters.gte(L_INDEX, leafCount))));
    }

    @Override
    public long countOutsideChain() {
        return checkpoints.countDocuments(Filters.nor(IN_CHAIN));
    }

    @Override
    public Optional<AuditCheckpoint> anySignedWithKeyVersion(int keyVersion) {
        return Optional
                .ofNullable(
                        checkpoints.find(Filters.and(IN_CHAIN, Filters.eq(F_KEY_VERSION, keyVersion))).sort(new Document(F_ID, -1)).limit(1).first())
                .map(MongoAuditCheckpointStore::fromDocument);
    }

    @Override
    public List<Integer> signingKeyVersions() {
        Set<Integer> versions = new TreeSet<>();
        for (BsonValue value : checkpoints.distinct(F_KEY_VERSION, IN_CHAIN, BsonValue.class)) {
            if (value.isNumber()) {
                versions.add(value.asNumber().intValue());
            }
        }
        return List.copyOf(versions);
    }

    private static Document toDocument(AuditCheckpoint c) {
        return new Document(F_ID, c.number()).append(F_CHECKPOINT_ID, c.id()).append(F_PREVIOUS, c.previousHash())
                .append(F_FROM, c.fromInclusive()).append(F_TO, c.toExclusive()).append(F_LEAF_COUNT, c.leafCount())
                .append(F_ROOT, c.merkleRoot()).append(F_CREATED, c.createdAt()).append(F_KEY_VERSION, c.keyVersion())
                .append(F_KEY_ID, c.keyId()).append(F_ALGORITHM, c.algorithm()).append(F_SIGNATURE, c.signature())
                .append(F_FORMAT, c.format());
    }

    private static AuditCheckpoint fromDocument(Document doc) {
        return new AuditCheckpoint(doc.getString(F_CHECKPOINT_ID), number(doc, F_ID), doc.getString(F_PREVIOUS), number(doc, F_FROM),
                number(doc, F_TO), number(doc, F_LEAF_COUNT), doc.getString(F_ROOT), number(doc, F_CREATED), (int) number(doc, F_KEY_VERSION),
                doc.getString(F_KEY_ID), doc.getString(F_ALGORITHM), doc.getString(F_SIGNATURE), doc.getString(F_FORMAT));
    }

    private static long number(Document doc, String field) {
        return doc.get(field) instanceof Number n ? n.longValue() : 0L;
    }
}
