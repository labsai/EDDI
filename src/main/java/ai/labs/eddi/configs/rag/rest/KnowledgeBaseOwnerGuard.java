/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.MediaSourceSettings;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.workflows.rest.RestWorkflowStore;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.RestUtilities;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The rules of a knowledge base with audience {@code OWNER}: who is recorded as
 * its owner, and that nobody else changes, runs or reads it.
 *
 * <p>
 * EDIT on it is not enough, not even an administrator's: whoever changes the
 * embedding endpoint or the vector store of the next run receives the owner's
 * files. Deleting it is left to the ordinary rules.
 *
 * <p>
 * Built with {@code new} it knows no caller, so it admits every ordinary
 * knowledge base and refuses every {@code OWNER} one.
 */
@ApplicationScoped
public class KnowledgeBaseOwnerGuard {

    private static final Logger LOGGER = Logger.getLogger(KnowledgeBaseOwnerGuard.class);

    private static final String RAG_HOST = "ai.labs.rag";

    @Inject
    SecurityIdentity securityIdentity;

    @Inject
    Instance<IRagStore> ragStore;

    @Inject
    Instance<ConnectionResolver> connectionResolver;

    @Inject
    Instance<IConnectionGrantStore> grantStore;

    /** The caller's principal name when authentication vouches for it. */
    public Optional<String> verifiedCaller() {
        if (securityIdentity == null || securityIdentity.isAnonymous() || securityIdentity.getPrincipal() == null) {
            return Optional.empty();
        }
        String name = securityIdentity.getPrincipal().getName();
        return name == null || name.isBlank() || ConnectionResolver.SERVICE_PRINCIPAL.equals(name) ? Optional.empty() : Optional.of(name);
    }

    /** Whether the caller is the recorded owner. */
    public boolean isOwner(RagConfiguration config) {
        return KnowledgeBaseAudience.isOwnedBy(config, verifiedCaller().orElse(null));
    }

    /**
     * Takes out of a configuration about to be shown, copied or exported what is
     * the owner's to know: whose it is and which of their folders it reads. For
     * anybody but the owner; the argument must not be the stored object.
     */
    public void hideFromOthers(RagConfiguration config) {
        if (KnowledgeBaseAudience.isOwnerOnly(config) && !isOwner(config)) {
            config.setOwner(null);
            config.setSources(null);
        }
    }

    /**
     * Drops who acknowledged that media goes to a provider, and when. The server
     * records it for one deployment and one person, so it does not leave with an
     * export.
     */
    public static void forgetMediaAcknowledger(RagConfiguration config) {
        if (config == null || config.getSources() == null) {
            return;
        }
        for (IngestionSource source : config.getSources()) {
            if (source != null && source.getSettings() != null && source.getSettings().getMedia() != null) {
                source.getSettings().getMedia().setAcknowledgedBy(null);
                source.getSettings().getMedia().setAcknowledgedAt(null);
            }
        }
    }

    /**
     * Whoever imports or copies a knowledge base that sends media to a provider is
     * the one who acknowledged that here, as for one they create: what the archive
     * or the original says about it names somebody else.
     */
    private void recordMediaAcknowledger(RagConfiguration config) {
        forgetMediaAcknowledger(config);
        if (config.getSources() == null) {
            return;
        }
        String caller = verifiedCaller().orElse("anonymous");
        for (IngestionSource source : config.getSources()) {
            MediaSourceSettings media = source == null || source.getSettings() == null ? null : source.getSettings().getMedia();
            if (media != null && media.isEnabled() && media.isAcknowledgeProviderProcessing()) {
                media.setAcknowledgedBy(caller);
                media.setAcknowledgedAt(Instant.now().toString());
            }
        }
    }

    /**
     * Refuses a caller who is not the owner; ordinary knowledge bases pass. One
     * whose owner was erased has none, so every save, upload and run is refused for
     * everybody: its id is never filled again.
     */
    public void requireOwner(RagConfiguration config) {
        if (!KnowledgeBaseAudience.isOwnerOnly(config)) {
            return;
        }
        if (KnowledgeBaseAudience.isOrphaned(config)) {
            throw new ForbiddenException("This knowledge base has no owner (it was erased, or copied without a signed-in user) and cannot "
                    + "be used again. Create a new knowledge base.");
        }
        if (!isOwner(config)) {
            throw new ForbiddenException("This knowledge base has audience '" + KnowledgeBaseAudience.OWNER
                    + "': only the person who created it may read, change or run it.");
        }
    }

    /**
     * Refuses to let anybody but the owner say which agents may answer from their
     * knowledge base, an administrator included: whoever else could, would decide
     * where the owner's documents go.
     */
    public void requireMayApprove(RagConfiguration config) {
        if (!isOwner(config)) {
            throw new ForbiddenException("Only the person who created this knowledge base can approve an agent for it, because it holds their "
                    + "documents. Ask them to approve it. An administrator can only take an approval back.");
        }
    }

    /** Records the caller as the owner of a new {@code OWNER} knowledge base. */
    public void prepareCreate(RagConfiguration config) {
        if (config == null) {
            return;
        }
        if (config.getOwner() != null) {
            throw new BadRequestException("owner is set by the server, from the identity that creates the knowledge base. Leave it out.");
        }
        requireEligible(config);
        if (KnowledgeBaseAudience.isOwnerOnly(config)) {
            config.setOwner(requireVerifiedCaller());
            requireUsableGrants(config);
        }
    }

    /**
     * Carries audience and owner forward and refuses any change of either.
     *
     * @param interactive
     *            false for an archive, a sync or an upgrade, whose sources may name
     *            a connection the caller has yet to link
     */
    public void prepareUpdate(RagConfiguration previous, RagConfiguration updated, boolean interactive) {
        if (updated == null) {
            return;
        }
        requireOwner(previous);
        if (updated.getAudience() == null) {
            updated.setAudience(previous.getAudience());
        }
        if (!KnowledgeBaseAudience.of(previous).equals(KnowledgeBaseAudience.of(updated))) {
            throw new BadRequestException("The audience of a knowledge base cannot be changed: what it already holds would change readers "
                    + "with it. Create a new knowledge base instead.");
        }
        if (updated.getOwner() == null) {
            updated.setOwner(previous.getOwner());
        } else if (!updated.getOwner().equals(previous.getOwner())) {
            throw new BadRequestException("owner is set by the server and cannot be changed. Leave it out.");
        }
        requireEligible(updated);
        if (interactive && KnowledgeBaseAudience.isOwnerOnly(updated)) {
            requireUsableGrants(updated);
        }
    }

    /**
     * Makes a copied or imported knowledge base the caller's own. Sources that read
     * a personal account arrive switched off: they named the original owner's
     * account and would now read the caller's, which is for the caller to turn on.
     * Without a verified caller it has no owner, so nobody can read it.
     */
    public void adopt(RagConfiguration config) {
        if (config == null) {
            return;
        }
        config.setOwner(null);
        requireEligible(config);
        recordMediaAcknowledger(config);
        if (!KnowledgeBaseAudience.isOwnerOnly(config)) {
            return;
        }
        config.setOwner(verifiedCaller().orElse(null));
        if (config.getOwner() == null) {
            LOGGER.warnf("Knowledge base '%s' has audience OWNER and is copied without a signed-in user, so it has no owner and nobody "
                    + "can read it", LogSanitizer.sanitize(config.getName()));
        }
        if (config.getSources() == null) {
            return;
        }
        for (IngestionSource source : config.getSources()) {
            if (KnowledgeBaseAudience.readsPersonalAccount(source)) {
                source.setEnabled(false);
                source.setCron(null);
            }
        }
    }

    /**
     * Only its owner adds a knowledge base with audience {@code OWNER} to a
     * workflow. Whoever writes the agent decides where a turn's text is sent, so
     * somebody else could bind it to an agent of theirs and wait for the owner to
     * talk to it. One without an owner answers nobody, and may be bound.
     *
     * @param alreadyReferenced
     *            references the stored workflow has, keyed as
     *            {@link RestWorkflowStore#referencedResources} keys them; an update
     *            may keep those
     */
    public void requireMayBind(WorkflowConfiguration workflow, Set<String> alreadyReferenced) {
        if (ragStore == null || !ragStore.isResolvable()) {
            return;
        }
        for (Map.Entry<String, URI> reference : RestWorkflowStore.referencedResources(workflow).entrySet()) {
            if (alreadyReferenced.contains(reference.getKey()) || !RAG_HOST.equals(reference.getValue().getHost())) {
                continue;
            }
            RagConfiguration knowledgeBase;
            try {
                knowledgeBase = ragStore.get().readNewestIncludingDeleted(RestUtilities.extractResourceId(reference.getValue()).getId());
            } catch (IResourceStore.ResourceStoreException e) {
                throw new IllegalStateException("Could not read the knowledge base a workflow step names", e);
            }
            if (KnowledgeBaseAudience.isOwnerOnly(knowledgeBase) && knowledgeBase.getOwner() != null) {
                requireOwner(knowledgeBase);
            }
        }
    }

    private static void requireEligible(RagConfiguration config) {
        String reason = KnowledgeBaseAudience.ineligibility(config);
        if (reason != null) {
            throw new BadRequestException(reason + ".");
        }
    }

    private String requireVerifiedCaller() {
        return verifiedCaller().orElseThrow(() -> new ForbiddenException("A knowledge base with audience '" + KnowledgeBaseAudience.OWNER
                + "' needs a signed-in user to own it. With authorization disabled no identity is verified."));
    }

    /**
     * An enabled source that reads the owner's account needs a connection that can
     * hold their grant, and the grant. Checked where the owner is looking; a run
     * checks again.
     */
    private void requireUsableGrants(RagConfiguration config) {
        if (config.getSources() == null) {
            return;
        }
        for (IngestionSource source : config.getSources()) {
            if (source == null || !source.isEnabled() || !KnowledgeBaseAudience.readsPersonalAccount(source)) {
                continue;
            }
            String name = source.getMicrosoft365Files().getConnection();
            String prefix = "microsoft365Files.connection of source '" + source.getName() + "': connection '" + name + "' ";
            if (connectionResolver == null || !connectionResolver.isResolvable() || grantStore == null || !grantStore.isResolvable()) {
                throw new BadRequestException(prefix + "cannot be used: connections are not available in this deployment.");
            }
            String reference = "${connection:" + name + "}";
            ConnectionResolver resolver = connectionResolver.get();
            try {
                if (resolver.bindingOf(reference).orElse(null) != Binding.PER_USER
                        || resolver.authTypeOf(reference).orElse(null) != AuthType.OAUTH2_AUTHORIZATION_CODE) {
                    throw new BadRequestException(prefix
                            + "must be an OAUTH2_AUTHORIZATION_CODE connection bound PER_USER to read a person's own OneDrive.");
                }
            } catch (ConnectionException e) {
                throw new BadRequestException(prefix + "could not be read: " + e.getMessage(), e);
            }
            ConnectionGrant grant = grantStore.get().find(ConnectionReference.DEFAULT_TENANT, name, config.getOwner()).orElse(null);
            if (grant == null || (grant.getStatus() != ConnectionGrant.Status.ACTIVE && grant.getStatus() != ConnectionGrant.Status.EXPIRED)) {
                throw new BadRequestException(prefix + "is not linked to your account. Link it first (Manager → Connections), "
                        + "or save the source switched off.");
            }
        }
    }
}
