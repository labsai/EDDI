/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.triggermanagement.mongo;

import org.bson.conversions.Bson;
import ai.labs.eddi.engine.org.OrgCollections;
import ai.labs.eddi.engine.triggermanagement.IAgentTriggerStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.ResourceAlreadyExistsException;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.triggermanagement.model.AgentTriggerConfiguration;
import ai.labs.eddi.utils.RuntimeUtilities;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.bson.Document;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * MongoDB implementation of {@link IAgentTriggerStore};
 * {@code DataStoreProducers} picks it or the PostgreSQL one by
 * {@code eddi.datastore.type}.
 *
 * @author ginccc
 */
@ApplicationScoped
@DefaultBean
public class AgentTriggerStore implements IAgentTriggerStore {
    private static final String COLLECTION_AGENT_TRIGGERS = "agenttriggers";
    private static final String INTENT_FIELD = "intent";
    private final MongoCollection<Document> collection;
    private final IDocumentBuilder documentBuilder;
    private final IJsonSerialization jsonSerialization;
    private final AgentTriggerResourceStore agentTriggerStore;

    @Inject
    public AgentTriggerStore(MongoDatabase database, IJsonSerialization jsonSerialization, IDocumentBuilder documentBuilder) {
        this.jsonSerialization = jsonSerialization;
        RuntimeUtilities.checkNotNull(database, "database");
        this.collection = database.getCollection(COLLECTION_AGENT_TRIGGERS);
        this.documentBuilder = documentBuilder;
        this.agentTriggerStore = new AgentTriggerResourceStore();
        collection.createIndex(Indexes.ascending(INTENT_FIELD), new IndexOptions().unique(true));
    }

    /**
     * Every filter on this store's collections goes through
     * {@link OrgCollections#filter}: unchanged before the marker, limited to the
     * bound org after it (plan §8.3).
     */
    private static Bson scoped(Bson filter) {
        return OrgCollections.filter(filter);
    }

    /** Every document this store writes carries the bound org (plan §8.1). */
    private static Document stamped(Document document) {
        return OrgCollections.stamp(document);
    }

    @Override
    public List<AgentTriggerConfiguration> readAllAgentTriggers() throws IResourceStore.ResourceStoreException {
        return agentTriggerStore.readAllAgentTriggers();
    }

    @Override
    public AgentTriggerConfiguration readAgentTrigger(String intent)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(intent, INTENT_FIELD);

        return agentTriggerStore.readAgentTrigger(intent);
    }

    @Override
    public void updateAgentTrigger(String intent, AgentTriggerConfiguration agentTriggerConfiguration)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        RuntimeUtilities.checkNotNull(intent, INTENT_FIELD);
        RuntimeUtilities.checkNotNull(agentTriggerConfiguration, "AgentTriggerConfiguration");

        agentTriggerStore.updateAgentTrigger(intent, agentTriggerConfiguration);
    }

    @Override
    public void createAgentTrigger(AgentTriggerConfiguration agentTriggerConfiguration)
            throws ResourceAlreadyExistsException, IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(agentTriggerConfiguration, "AgentTriggerConfiguration");

        agentTriggerStore.createAgentTrigger(agentTriggerConfiguration);
    }

    @Override
    public void deleteAgentTrigger(String intent) throws IResourceStore.ResourceNotFoundException {
        RuntimeUtilities.checkNotNull(intent, INTENT_FIELD);

        agentTriggerStore.deleteAgentTrigger(intent);
    }

    /**
     * The filter is the stored document itself, every field included, so the
     * replace matches only while nothing about the trigger has changed since it was
     * compared.
     */
    @Override
    public boolean updateAgentTriggerIfUnchanged(String intent, AgentTriggerConfiguration expected, AgentTriggerConfiguration update)
            throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(intent, INTENT_FIELD);
        RuntimeUtilities.checkNotNull(update, "AgentTriggerConfiguration");
        Document current = currentIfRoutingAs(intent, expected);
        if (current == null) {
            return false;
        }
        Document replacement = agentTriggerStore.createDocument(update);
        return collection.replaceOne(scoped(current), stamped(replacement)).getMatchedCount() == 1;
    }

    @Override
    public boolean deleteAgentTriggerIfUnchanged(String intent, AgentTriggerConfiguration expected) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(intent, INTENT_FIELD);
        Document current = currentIfRoutingAs(intent, expected);
        return current != null && collection.deleteOne(scoped(current)).getDeletedCount() == 1;
    }

    /**
     * The stored document, or {@code null} when it is gone or routes differently.
     */
    private Document currentIfRoutingAs(String intent, AgentTriggerConfiguration expected) throws IResourceStore.ResourceStoreException {
        Document current = collection.find(scoped(new Document(INTENT_FIELD, intent))).first();
        if (current == null) {
            return null;
        }
        try {
            AgentTriggerConfiguration stored = documentBuilder.build(current, AgentTriggerConfiguration.class);
            return IAgentTriggerStore.routesIdentically(expected, stored) ? current : null;
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    private class AgentTriggerResourceStore {
        AgentTriggerConfiguration readAgentTrigger(String intent)
                throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

            Document filter = new Document();
            filter.put(INTENT_FIELD, intent);

            try {
                Document document = collection.find(scoped(filter)).first();
                if (document == null) {
                    String message = "AgentTriggerConfiguration with intent=%s does not exist";
                    message = String.format(message, intent);
                    throw new IResourceStore.ResourceNotFoundException(message);
                }
                return documentBuilder.build(document, AgentTriggerConfiguration.class);
            } catch (IOException e) {
                throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
            }
        }

        List<AgentTriggerConfiguration> readAllAgentTriggers() throws IResourceStore.ResourceStoreException {

            List<AgentTriggerConfiguration> agentTriggers = new ArrayList<>();
            try {
                for (var document : collection.find(scoped(new Document()))) {
                    agentTriggers.add(documentBuilder.build(document, AgentTriggerConfiguration.class));
                }

                return agentTriggers;
            } catch (IOException e) {
                throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
            }
        }

        void updateAgentTrigger(String intent, AgentTriggerConfiguration agentTriggerConfiguration)
                throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

            Document document = createDocument(agentTriggerConfiguration);
            var result = collection.replaceOne(scoped(new Document(INTENT_FIELD, intent)), stamped(document));
            if (result.getMatchedCount() == 0) {
                String message = "AgentTriggerConfiguration with intent=%s does not exist";
                message = String.format(message, intent);
                throw new IResourceStore.ResourceNotFoundException(message);
            }
        }

        void createAgentTrigger(AgentTriggerConfiguration agentTriggerConfiguration)
                throws IResourceStore.ResourceStoreException, ResourceAlreadyExistsException {

            Document existing = collection.find(scoped(new Document(INTENT_FIELD, agentTriggerConfiguration.getIntent()))).first();
            if (existing != null) {
                throw alreadyExists(agentTriggerConfiguration.getIntent());
            }

            try {
                collection.insertOne(stamped(createDocument(agentTriggerConfiguration)));
            } catch (MongoWriteException e) {
                // The read above and this insert are not atomic, and the read sees this org's
                // triggers only: a concurrent create, or another org's trigger for the intent,
                // is refused by the unique index. Answered as the read would have, so neither
                // the driver's text nor the other org reaches the caller.
                if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                    throw alreadyExists(agentTriggerConfiguration.getIntent());
                }
                throw e;
            }
        }

        private static ResourceAlreadyExistsException alreadyExists(String intent) {
            return new ResourceAlreadyExistsException(String.format("AgentTriggerConfiguration with intent=%s already exists", intent));
        }

        void deleteAgentTrigger(String intent) throws IResourceStore.ResourceNotFoundException {
            var result = collection.deleteOne(scoped(new Document(INTENT_FIELD, intent)));
            if (result.getDeletedCount() == 0) {
                throw new IResourceStore.ResourceNotFoundException(
                        String.format("AgentTriggerConfiguration with intent=%s does not exist", intent));
            }
        }

        private Document createDocument(AgentTriggerConfiguration agentTriggerConfiguration) throws IResourceStore.ResourceStoreException {
            try {
                return jsonSerialization.deserialize(jsonSerialization.serialize(agentTriggerConfiguration), Document.class);
            } catch (IOException e) {
                throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
            }
        }
    }
}
