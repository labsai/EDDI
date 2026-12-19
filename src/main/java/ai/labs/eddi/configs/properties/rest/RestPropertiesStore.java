/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.rest;

import ai.labs.eddi.configs.properties.IRestPropertiesStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.TurnOrigin;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REST endpoint for flat property operations. Delegates to
 * {@link IUserMemoryStore}, which operates on {@code global} entries in the
 * {@code usermemories} collection.
 * <p>
 * Every method is ownership-checked against the {@code userId} path parameter,
 * exactly as {@code RestUserMemoryStore} does over the same store. Without it
 * this endpoint is a write primitive into someone else's system prompt.
 */
@ApplicationScoped
@OrgBound
public class RestPropertiesStore implements IRestPropertiesStore {
    private final IUserMemoryStore userMemoryStore;
    private final SecurityIdentity identity;
    private final OwnershipValidator ownershipValidator;

    private static final Logger log = Logger.getLogger(RestPropertiesStore.class);

    @Inject
    public RestPropertiesStore(IUserMemoryStore userMemoryStore,
            SecurityIdentity identity,
            OwnershipValidator ownershipValidator) {
        this.userMemoryStore = userMemoryStore;
        this.identity = identity;
        this.ownershipValidator = ownershipValidator;
    }

    @Override
    public Properties readProperties(String userId) {
        ownershipValidator.validateUserAccess(identity, userId);
        try {
            return userMemoryStore.readProperties(userId);
        } catch (Exception e) {
            log.error(e.getLocalizedMessage(), e);
            throw new RuntimeException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public Response mergeProperties(String userId, Properties properties) {
        ownershipValidator.validateUserAccess(identity, userId);
        if (properties != null) {
            for (String key : properties.keySet()) {
                if (UserMemoryWriteRules.isDocumentCardKey(key)) {
                    // A merge is a global upsert keyed on (userId, key): it would overwrite
                    // a document's memory card.
                    return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", UserMemoryWriteRules.documentCardKeyRefusal()))
                            .build();
                }
                if (IUserMemoryStore.isRefusedWriteKey(key)) {
                    // A merge is a global upsert keyed on (userId, key): "false" here
                    // overwrote an admin's Art. 18 restriction in place.
                    return Response.status(Response.Status.BAD_REQUEST)
                            .entity(Map.of("error", new IUserMemoryStore.ReservedMemoryKeyException(key).getMessage())).build();
                }
            }
        }
        try {
            // A request a mail-started turn made stores its taint (UserMemoryEntry#origin),
            // so no untainted conversation is shown what it wrote. Otherwise only an
            // administrator's merge clears a key's taint
            // (UserMemoryWriteRules#originOfWrite).
            String origin = TurnOrigin.current();
            if (origin != null) {
                userMemoryStore.mergeProperties(userId, properties, origin);
            } else if (properties == null || properties.isEmpty() || ownershipValidator.isAdmin(identity)) {
                userMemoryStore.mergeProperties(userId, properties);
            } else {
                mergeKeepingTaints(userId, properties);
            }
            return Response.ok().build();
        } catch (Exception e) {
            log.error(e.getLocalizedMessage(), e);
            throw new RuntimeException(e.getLocalizedMessage(), e);
        }
    }

    /**
     * An ordinary user's untainted merge: each key keeps the origin of the global
     * entry it replaces, so a merge cannot clear the taint a mail-started turn left
     * on a value. Keys with no tainted entry are merged untainted.
     */
    private void mergeKeepingTaints(String userId, Properties properties) throws IResourceStore.ResourceStoreException {
        Map<String, String> taints = new HashMap<>();
        for (UserMemoryEntry stored : userMemoryStore.getAllEntries(userId)) {
            if (stored.visibility() == Visibility.global && stored.isTainted() && properties.containsKey(stored.key())) {
                taints.put(stored.key(), stored.origin());
            }
        }
        if (taints.isEmpty()) {
            userMemoryStore.mergeProperties(userId, properties);
            return;
        }
        Properties untainted = new Properties();
        Map<String, Properties> byOrigin = new LinkedHashMap<>();
        for (Map.Entry<String, Object> property : properties.entrySet()) {
            String origin = taints.get(property.getKey());
            if (origin == null) {
                untainted.put(property.getKey(), property.getValue());
            } else {
                byOrigin.computeIfAbsent(origin, ignored -> new Properties()).put(property.getKey(), property.getValue());
            }
        }
        if (!untainted.isEmpty()) {
            userMemoryStore.mergeProperties(userId, untainted);
        }
        for (Map.Entry<String, Properties> tainted : byOrigin.entrySet()) {
            userMemoryStore.mergeProperties(userId, tainted.getValue(), tainted.getKey());
        }
    }

    @Override
    public Response deleteProperties(String userId) {
        ownershipValidator.validateUserAccess(identity, userId);
        try {
            userMemoryStore.deleteProperties(userId);
            return Response.ok().build();
        } catch (Exception e) {
            log.error(e.getLocalizedMessage(), e);
            throw new RuntimeException(e.getLocalizedMessage(), e);
        }
    }
}
