/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.feedback;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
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
import org.bson.conversions.Bson;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * MongoDB {@link ITeamsReplyStore}: collection {@value #COLLECTION}, unique on
 * (appId, conversationId, messageId), with a TTL index on {@code expiresAt}.
 * {@link #find} checks the expiry itself, because the TTL monitor runs only
 * about once a minute.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@DefaultBean
public class MongoTeamsReplyStore implements ITeamsReplyStore {

    static final String COLLECTION = "teams_replies";

    private static final String APP_ID = "appId";
    private static final String CONVERSATION_ID = "conversationId";
    private static final String MESSAGE_ID = "messageId";
    private static final String EDDI_CONVERSATION_ID = "eddiConversationId";
    private static final String STEP_INDEX = "stepIndex";
    private static final String USER_ID = "userId";
    private static final String EXPIRES_AT = "expiresAt";

    private final MongoCollection<Document> replies;

    @Inject
    public MongoTeamsReplyStore(MongoDatabase database) {
        this.replies = database.getCollection(COLLECTION);
        replies.createIndex(Indexes.compoundIndex(Indexes.ascending(APP_ID), Indexes.ascending(CONVERSATION_ID), Indexes.ascending(MESSAGE_ID)),
                new IndexOptions().name("idx_teams_reply_key").unique(true));
        replies.createIndex(Indexes.ascending(USER_ID), new IndexOptions().name("idx_teams_reply_user"));
        replies.createIndex(Indexes.ascending(EDDI_CONVERSATION_ID), new IndexOptions().name("idx_teams_reply_eddi_conversation"));
        replies.createIndex(Indexes.ascending(EXPIRES_AT), new IndexOptions().name("idx_teams_reply_ttl").expireAfter(0L, TimeUnit.SECONDS));
    }

    @Override
    public void put(TeamsReply reply) {
        Document document = new Document(APP_ID, reply.appId())
                .append(CONVERSATION_ID, reply.conversationId())
                .append(MESSAGE_ID, reply.messageId())
                .append(EDDI_CONVERSATION_ID, reply.eddiConversationId())
                .append(STEP_INDEX, reply.stepIndex())
                .append(USER_ID, reply.userId())
                .append(EXPIRES_AT, Date.from(reply.expiresAt()));
        replies.replaceOne(key(reply.appId(), reply.conversationId(), reply.messageId()), document, new ReplaceOptions().upsert(true));
    }

    @Override
    public Optional<TeamsReply> find(String appId, String conversationId, String messageId) {
        Document document = replies.find(Filters.and(key(appId, conversationId, messageId), Filters.gt(EXPIRES_AT, new Date()))).first();
        return Optional.ofNullable(document).map(MongoTeamsReplyStore::toReply);
    }

    @Override
    public List<TeamsReply> findByUser(String userId) {
        List<TeamsReply> result = new ArrayList<>();
        if (userId == null) {
            return result;
        }
        for (Document document : replies.find(Filters.eq(USER_ID, userId))) {
            result.add(toReply(document));
        }
        return result;
    }

    @Override
    public long deleteByUser(String userId) {
        if (userId == null) {
            return 0;
        }
        return replies.deleteMany(Filters.eq(USER_ID, userId)).getDeletedCount();
    }

    @Override
    public long countByUser(String userId) {
        return userId == null ? 0 : committed().countDocuments(Filters.eq(USER_ID, userId));
    }

    @Override
    public void deleteMessage(String eddiConversationId, String messageId) {
        replies.deleteMany(Filters.and(Filters.eq(EDDI_CONVERSATION_ID, eddiConversationId), Filters.eq(MESSAGE_ID, messageId)));
    }

    @Override
    public long deleteByConversation(String eddiConversationId) {
        return replies.deleteMany(Filters.eq(EDDI_CONVERSATION_ID, eddiConversationId)).getDeletedCount();
    }

    @Override
    public long countByConversation(String eddiConversationId) {
        return committed().countDocuments(Filters.eq(EDDI_CONVERSATION_ID, eddiConversationId));
    }

    /** For the erasure's verification: no lagging read may say "gone". */
    private MongoCollection<Document> committed() {
        return replies.withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY);
    }

    @Override
    public long deleteExpired() {
        return replies.deleteMany(Filters.lte(EXPIRES_AT, new Date())).getDeletedCount();
    }

    private static Bson key(String appId, String conversationId, String messageId) {
        return Filters.and(Filters.eq(APP_ID, appId), Filters.eq(CONVERSATION_ID, conversationId), Filters.eq(MESSAGE_ID, messageId));
    }

    private static TeamsReply toReply(Document document) {
        Date expires = document.getDate(EXPIRES_AT);
        Integer step = document.getInteger(STEP_INDEX);
        return new TeamsReply(document.getString(APP_ID), document.getString(CONVERSATION_ID), document.getString(MESSAGE_ID),
                document.getString(EDDI_CONVERSATION_ID), step == null ? -1 : step, document.getString(USER_ID),
                expires != null ? expires.toInstant() : Instant.EPOCH);
    }
}
