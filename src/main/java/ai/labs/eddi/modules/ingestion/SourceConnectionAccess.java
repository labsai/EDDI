/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.quarkus.security.ForbiddenException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Whether the caller may point an ingestion source at a connection.
 *
 * <p>
 * A {@code googleDrive} or {@code microsoft365Files} source names a
 * {@code SERVICE} connection, and a run copies whatever that connection's
 * account (or app) can read into the knowledge base — an audience that need not
 * be the Drive's or the library's. EDIT on the knowledge base does not by
 * itself say the editor may use somebody else's connection, so naming one needs
 * {@code USE} on it: the rule a connection-backed channel integration applies
 * to its {@code platformConfig.connection}
 * ({@code ChannelConnectionCredentials}), checked the same way
 * ({@link ResourceAccessGuard#requireUseAccess}).
 *
 * <p>
 * Checked when a knowledge base is saved or imported, and again when a caller
 * runs or previews a source, since the version run may differ from the one
 * saved last. A scheduled run has no caller, so it runs on the authority of the
 * save that scheduled it — exactly as a channel's send runs on its save. A
 * connection that does not exist and one the caller may not use get the same
 * answer, so the check cannot be used to find out which connections exist.
 * Administrators, and every caller where workspaces are not enforced, pass.
 */
@ApplicationScoped
public class SourceConnectionAccess {

    private static final Logger LOGGER = Logger.getLogger(SourceConnectionAccess.class);

    private final IConnectionStore connectionStore;
    private final ResourceAccessGuard accessGuard;

    @Inject
    public SourceConnectionAccess(IConnectionStore connectionStore, ResourceAccessGuard accessGuard) {
        this.connectionStore = connectionStore;
        this.accessGuard = accessGuard;
    }

    /**
     * The refusal for the first source of {@code knowledgeBase} whose connection
     * the caller may not use, if any.
     */
    public Optional<String> refusalFor(RagConfiguration knowledgeBase) {
        if (knowledgeBase == null || knowledgeBase.getSources() == null) {
            return Optional.empty();
        }
        for (IngestionSource source : knowledgeBase.getSources()) {
            Optional<String> refusal = refusalFor(source);
            if (refusal.isPresent()) {
                return refusal;
            }
        }
        return Optional.empty();
    }

    /**
     * The refusal for {@code source}'s connection, if the caller may not use it.
     */
    public Optional<String> refusalFor(IngestionSource source) {
        NamedConnection named = connectionOf(source);
        if (named == null || accessGuard.seesEverything()) {
            return Optional.empty();
        }
        String name = named.name();
        String uniform = named.field() + " of source '" + source.getName() + "': no usable connection '" + name
                + "' — it does not exist, or you may not use it. Ask its owner to share it with you, or ask an "
                + "administrator to set up this source.";
        String id;
        try {
            id = connectionStore.idOfName(ConnectionReference.DEFAULT_TENANT, name);
        } catch (IResourceStore.ResourceStoreException e) {
            LOGGER.warnf("Could not look up connection '%s' for an ingestion source: %s", sanitize(name),
                    sanitize(e.getMessage()));
            return Optional.of(named.field() + " of source '" + source.getName()
                    + "' could not be checked right now. Please retry.");
        }
        if (id == null) {
            return Optional.of(uniform);
        }
        try {
            accessGuard.requireUseAccess(id, "connection");
        } catch (ForbiddenException e) {
            return Optional.of(uniform);
        }
        return Optional.empty();
    }

    /**
     * Refuses, with a {@link ForbiddenException}, a caller who may not use
     * {@code source}'s connection.
     */
    public void requireMayUse(IngestionSource source) {
        Optional<String> refusal = refusalFor(source);
        if (refusal.isPresent()) {
            throw new ForbiddenException(refusal.get());
        }
    }

    /**
     * Refuses, with a {@link ForbiddenException}, a caller who may not use a
     * connection one of the sources of {@code knowledgeBase} names.
     */
    public void requireMayUseAll(RagConfiguration knowledgeBase) {
        Optional<String> refusal = refusalFor(knowledgeBase);
        if (refusal.isPresent()) {
            throw new ForbiddenException(refusal.get());
        }
    }

    /**
     * Like {@link #requireMayUseAll}, but only for the enabled sources: a disabled
     * source is never run, so a connection the caller may not use does not block
     * what only runs the others (a re-embed).
     */
    public void requireMayUseEnabled(RagConfiguration knowledgeBase) {
        if (knowledgeBase == null || knowledgeBase.getSources() == null) {
            return;
        }
        for (IngestionSource source : knowledgeBase.getSources()) {
            if (source != null && source.isEnabled()) {
                requireMayUse(source);
            }
        }
    }

    /** A connection a source names, and the field that names it. */
    record NamedConnection(String field, String name) {
    }

    /**
     * The connection a source of its own type names, or null for a source that
     * names none. A source switched to another type keeps its old block; it never
     * reads it, so it must not need that connection.
     */
    static NamedConnection connectionOf(IngestionSource source) {
        if (source == null) {
            return null;
        }
        String type = source.typeOrDefault();
        String name;
        String field;
        if (IngestionSource.TYPE_GOOGLE_DRIVE.equals(type) && source.getGoogleDrive() != null) {
            name = source.getGoogleDrive().getConnection();
            field = "googleDrive.connection";
        } else if (IngestionSource.TYPE_MICROSOFT_365_FILES.equals(type) && source.getMicrosoft365Files() != null) {
            name = source.getMicrosoft365Files().getConnection();
            field = "microsoft365Files.connection";
        } else {
            return null;
        }
        return name == null || name.isBlank() ? null : new NamedConnection(field, name.trim());
    }
}
