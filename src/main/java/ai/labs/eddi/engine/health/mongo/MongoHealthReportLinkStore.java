/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthReportLinkStore;
import ai.labs.eddi.engine.health.model.HealthReportLink;
import com.mongodb.MongoException;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.lt;
import static com.mongodb.client.model.Updates.set;

/**
 * MongoDB implementation of {@link IHealthReportLinkStore}: collection
 * {@code healthreportlinks}, {@code _id} the link id, a unique index on the
 * token hash (the only way a public request finds a link).
 */
@ApplicationScoped
@DefaultBean
public class MongoHealthReportLinkStore implements IHealthReportLinkStore {

    static final String COLLECTION = "healthreportlinks";

    private final MongoCollection<Document> links;

    @Inject
    public MongoHealthReportLinkStore(MongoDatabase database) {
        this(database.getCollection(COLLECTION));
        links.createIndex(Indexes.ascending("tokenHash"), new IndexOptions().name("idx_health_report_links_token").unique(true).background(true));
        links.createIndex(Indexes.ascending("agentId", "createdAt"), new IndexOptions().name("idx_health_report_links_agent").background(true));
        links.createIndex(Indexes.ascending("expiresAt"), new IndexOptions().name("idx_health_report_links_expires").background(true));
        links.createIndex(Indexes.ascending("createdBy"), new IndexOptions().name("idx_health_report_links_creator").background(true));
    }

    /** For tests: a collection without index creation. */
    MongoHealthReportLinkStore(MongoCollection<Document> links) {
        this.links = links;
    }

    @Override
    public void create(HealthReportLink link) {
        try {
            links.insertOne(new Document("_id", link.id()).append("agentId", link.agentId()).append("tokenHash", link.tokenHash())
                    .append("sections", link.sections()).append("period", link.period()).append("createdAt", date(link.createdAt()))
                    .append("createdBy", link.createdBy()).append("expiresAt", date(link.expiresAt()))
                    .append("creatorTeams", link.creatorTeams()).append("creatorAdmin", link.creatorAdmin()));
        } catch (MongoException e) {
            throw new HealthStoreException("Could not store a health report link", e);
        }
    }

    @Override
    public Optional<HealthReportLink> findByTokenHash(String tokenHash) {
        try {
            // Primary, named explicitly whatever the client default: a lagging secondary
            // would still
            // resolve a revoked token, or miss a link just created, a miss the
            // endpoint's negative cache then remembers.
            return Optional.ofNullable(links.withReadPreference(ReadPreference.primary()).find(eq("tokenHash", tokenHash)).first())
                    .map(MongoHealthReportLinkStore::link);
        } catch (MongoException e) {
            throw new HealthStoreException("Could not read a health report link", e);
        }
    }

    @Override
    public List<HealthReportLink> listByAgent(String agentId) {
        try {
            List<HealthReportLink> found = new ArrayList<>();
            for (Document d : links.find(eq("agentId", agentId)).sort(Sorts.descending("createdAt"))) {
                found.add(link(d));
            }
            return found;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not list health report links", e);
        }
    }

    @Override
    public boolean delete(String agentId, String id) {
        try {
            return links.deleteOne(and(eq("_id", id), eq("agentId", agentId))).getDeletedCount() > 0;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not revoke a health report link", e);
        }
    }

    @Override
    public long deleteByAgent(String agentId) {
        try {
            return links.deleteMany(eq("agentId", agentId)).getDeletedCount();
        } catch (MongoException e) {
            throw new HealthStoreException("Could not revoke the health report links of an agent", e);
        }
    }

    @Override
    public List<HealthReportLink> listByCreator(String userId) {
        try {
            List<HealthReportLink> found = new ArrayList<>();
            for (Document d : links.find(eq("createdBy", userId)).sort(Sorts.descending("createdAt"))) {
                found.add(link(d));
            }
            return found;
        } catch (MongoException e) {
            throw new HealthStoreException("Could not list health report links", e);
        }
    }

    @Override
    public long deleteExpiredBefore(Instant before) {
        try {
            return links.deleteMany(lt("expiresAt", Date.from(before))).getDeletedCount();
        } catch (MongoException e) {
            throw new HealthStoreException("Could not delete expired health report links", e);
        }
    }

    @Override
    public long clearCreator(String userId) {
        if (userId == null) {
            return 0;
        }
        try {
            // The creator's team snapshot and admin flag go with the name: they describe
            // the person, and an admin flag left behind would still authorise the link.
            return links.updateMany(eq("createdBy", userId),
                    Updates.combine(set("createdBy", null), set("creatorTeams", List.of()), set("creatorAdmin", false))).getModifiedCount();
        } catch (MongoException e) {
            throw new HealthStoreException("Could not clear the creator of health report links", e);
        }
    }

    private static Date date(Instant instant) {
        return instant == null ? null : Date.from(instant);
    }

    private static HealthReportLink link(Document d) {
        Date created = d.getDate("createdAt");
        Date expires = d.getDate("expiresAt");
        return new HealthReportLink(d.getString("_id"), d.getString("agentId"), d.getString("tokenHash"), d.getList("sections", String.class),
                d.getString("period"), created == null ? null : created.toInstant(), d.getString("createdBy"),
                expires == null ? null : expires.toInstant(), d.getList("creatorTeams", String.class),
                Boolean.TRUE.equals(d.getBoolean("creatorAdmin")));
    }
}
