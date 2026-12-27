/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.engine.org.OrgCollections;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * MongoDB implementation of {@link IKnowledgeBaseApprovalStore}, in the
 * collection {@code knowledge_base_approvals}.
 */
@ApplicationScoped
@DefaultBean
public class MongoKnowledgeBaseApprovalStore implements IKnowledgeBaseApprovalStore {

    static final String COLLECTION = "knowledge_base_approvals";

    private static final String RAG_ID = "ragId";
    private static final String OWNER = "ownerUserId";
    private static final String AGENT_ID = "agentId";
    private static final String AGENT_VERSION = "agentVersion";
    private static final String DIGEST = "digest";
    private static final String PARTS = "parts";
    private static final String APPROVED_AT = "approvedAt";

    private final MongoCollection<Document> approvals;

    @Inject
    public MongoKnowledgeBaseApprovalStore(MongoDatabase database) {
        // The primary throughout: an approval taken back must not go on counting on a
        // lagging member.
        this.approvals = database.getCollection(COLLECTION).withReadPreference(ReadPreference.primary());
        this.approvals.createIndex(Indexes.ascending(RAG_ID, OWNER, AGENT_ID, AGENT_VERSION),
                new IndexOptions().name("idx_kb_approval").unique(true));
        this.approvals.createIndex(Indexes.ascending(OWNER), new IndexOptions().name("idx_kb_approval_owner"));
        this.approvals.createIndex(Indexes.ascending(AGENT_ID), new IndexOptions().name("idx_kb_approval_agent"));
    }

    private static Bson scoped(Bson filter) {
        return OrgCollections.filter(filter);
    }

    private static Bson stampedUpdate(Bson update) {
        return OrgCollections.stampUpdate(update);
    }

    private static Bson ofKnowledgeBase(String ragId, String ownerUserId) {
        return Filters.and(Filters.eq(RAG_ID, ragId), Filters.eq(OWNER, ownerUserId));
    }

    private static Bson ofAgent(String ragId, String ownerUserId, String agentId) {
        return Filters.and(ofKnowledgeBase(ragId, ownerUserId), Filters.eq(AGENT_ID, agentId));
    }

    @Override
    public void approve(KnowledgeBaseApproval approval) {
        try {
            upsert(approval);
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                throw e;
            }
            // Two approvals of one version at the same moment: the second finds the
            // document the first inserted.
            upsert(approval);
        }
    }

    private void upsert(KnowledgeBaseApproval approval) {
        Bson key = Filters.and(ofAgent(approval.ragId(), approval.ownerUserId(), approval.agentId()),
                Filters.eq(AGENT_VERSION, approval.agentVersion()));
        Bson update = Updates.combine(Updates.set(DIGEST, approval.digest()), Updates.set(PARTS, approval.parts()),
                Updates.set(APPROVED_AT, Date.from(approval.approvedAt())));
        approvals.updateOne(scoped(key), stampedUpdate(update), new UpdateOptions().upsert(true));
    }

    @Override
    public boolean isApproved(String ragId, String ownerUserId, String agentId, String digest) {
        if (digest == null) {
            return false;
        }
        return approvals.find(scoped(Filters.and(ofAgent(ragId, ownerUserId, agentId), Filters.eq(DIGEST, digest)))).first() != null;
    }

    @Override
    public boolean hasApproval(String agentId) {
        return approvals.find(scoped(Filters.eq(AGENT_ID, agentId))).first() != null;
    }

    @Override
    public List<KnowledgeBaseApproval> findByKnowledgeBase(String ragId, String ownerUserId, int limit) {
        return find(ofKnowledgeBase(ragId, ownerUserId), limit);
    }

    @Override
    public List<KnowledgeBaseApproval> findByAgent(String ragId, String ownerUserId, String agentId, int limit) {
        return find(ofAgent(ragId, ownerUserId, agentId), limit);
    }

    @Override
    public List<KnowledgeBaseApproval> findByOwner(String ownerUserId, int limit) {
        return find(Filters.eq(OWNER, ownerUserId), limit);
    }

    private List<KnowledgeBaseApproval> find(Bson filter, int limit) {
        return approvals.find(scoped(filter)).sort(Sorts.orderBy(Sorts.descending(APPROVED_AT, AGENT_VERSION), Sorts.ascending(RAG_ID, AGENT_ID)))
                .limit(Math.max(1, limit)).map(MongoKnowledgeBaseApprovalStore::toApproval).into(new ArrayList<>());
    }

    @Override
    public int revoke(String ragId, String ownerUserId, String agentId, int agentVersion, String digest) {
        Bson which = digest == null
                ? Filters.eq(AGENT_VERSION, agentVersion)
                : Filters.or(Filters.eq(AGENT_VERSION, agentVersion), Filters.eq(DIGEST, digest));
        return delete(Filters.and(ofAgent(ragId, ownerUserId, agentId), which));
    }

    @Override
    public int revokeAgent(String ragId, String ownerUserId, String agentId) {
        return delete(ofAgent(ragId, ownerUserId, agentId));
    }

    @Override
    public int deleteByKnowledgeBase(String ragId) {
        return delete(Filters.eq(RAG_ID, ragId));
    }

    @Override
    public int deleteByOwner(String ownerUserId) {
        return delete(Filters.eq(OWNER, ownerUserId));
    }

    private int delete(Bson filter) {
        return (int) approvals.deleteMany(scoped(filter)).getDeletedCount();
    }

    private static KnowledgeBaseApproval toApproval(Document document) {
        Date approvedAt = document.getDate(APPROVED_AT);
        return new KnowledgeBaseApproval(document.getString(RAG_ID), document.getString(OWNER), document.getString(AGENT_ID),
                document.getInteger(AGENT_VERSION, 0), document.getString(DIGEST), document.getString(PARTS),
                approvedAt == null ? null : approvedAt.toInstant());
    }
}
