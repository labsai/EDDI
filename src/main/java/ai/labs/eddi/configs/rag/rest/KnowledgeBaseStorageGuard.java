/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * Decides, when a knowledge base is written, which vector store it may address
 * — see {@link KnowledgeBaseStorage} for the layouts.
 *
 * <ul>
 * <li>Every <strong>new</strong> knowledge base — created, duplicated or
 * imported — gets the per-id layout. Choosing the 6.5.0 name layout for a new
 * one is what would let it share another knowledge base's store just by sharing
 * its name.</li>
 * <li>An <strong>update</strong> that omits {@code storeNamespace} keeps the
 * stored value, so a client that does not know the field cannot move a
 * knowledge base's store by saving it. Switching back from {@code "id"} to
 * {@code "name"} is refused. Renaming a knowledge base that still uses the name
 * layout moves it to the per-id layout: in 6.5.0 a rename already moved it to a
 * new, empty store (the one named after the new name — possibly another
 * knowledge base's), so the only thing that changes is that the new store is
 * its own.</li>
 * <li>An <strong>explicit</strong> physical location ({@code table},
 * {@code collectionName}, {@code indexName}) may not use EDDI's reserved
 * {@code eddi_kb} prefix, and may only name a location another knowledge base
 * already uses if the caller may edit that knowledge base too. A check that
 * cannot see every other knowledge base — too many to scan, or one that cannot
 * be read — refuses the location. Checked only when the value is new or
 * changed, so a stored configuration is never refused on a save that does not
 * touch it.</li>
 * </ul>
 */
@ApplicationScoped
public class KnowledgeBaseStorageGuard {

    private static final Logger LOGGER = Logger.getLogger(KnowledgeBaseStorageGuard.class);

    private static final String RAG_DESCRIPTOR_TYPE = "ai.labs.rag";
    private static final int PAGE_SIZE = 500;
    private static final int MAX_PAGES = 40;

    private final IRagStore ragStore;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final ResourceAccessGuard resourceAccessGuard;

    @Inject
    public KnowledgeBaseStorageGuard(IRagStore ragStore, IDocumentDescriptorStore documentDescriptorStore,
            ResourceAccessGuard resourceAccessGuard) {
        this.ragStore = ragStore;
        this.documentDescriptorStore = documentDescriptorStore;
        this.resourceAccessGuard = resourceAccessGuard;
    }

    /**
     * Stamps the per-id layout on a knowledge base about to be created, and checks
     * an explicit physical location.
     *
     * @param refuseNameLayout
     *            {@code true} on the REST create, where asking for {@code "name"}
     *            is refused with a 400; {@code false} on duplicate and import,
     *            where the copied value is simply replaced
     */
    public void prepareNew(RagConfiguration config, boolean refuseNameLayout) {
        if (config == null) {
            return;
        }
        if (refuseNameLayout && KnowledgeBaseStorage.NAMESPACE_NAME.equals(config.getStoreNamespace())) {
            throw new BadRequestException("storeNamespace '" + KnowledgeBaseStorage.NAMESPACE_NAME + "' is the 6.5.0 layout, kept only "
                    + "for knowledge bases that already use it. A new knowledge base is addressed by its id; omit storeNamespace.");
        }
        config.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        requireEligibleIfDocumentIndex(config);
        if (DocumentIndexEligibility.isDocumentIndex(config)) {
            requireLiteralServerParameters(config);
        }
        requireUsableExplicitLocation(null, config);
    }

    /**
     * Carries the layout forward, refuses a switch back to the name layout,
     * migrates a renamed name-layout knowledge base, and checks a changed explicit
     * physical location.
     *
     * @param previous
     *            the version being replaced. Callers must have read it: a
     *            {@code null} here is judged as an ordinary knowledge base, so
     *            {@link RestRagStore#updateRag} fails an update whose previous
     *            version cannot be read rather than pass it on
     */
    public void prepareUpdate(String id, RagConfiguration previous, RagConfiguration updated) {
        if (updated == null) {
            return;
        }
        String previousNamespace = previous == null ? null : previous.getStoreNamespace();
        if (updated.getStoreNamespace() == null) {
            updated.setStoreNamespace(previousNamespace);
        }
        if (KnowledgeBaseStorage.usesIdNamespace(previous) && !KnowledgeBaseStorage.usesIdNamespace(updated)) {
            throw new BadRequestException("This knowledge base is addressed by its id; it cannot be switched back to storeNamespace '"
                    + KnowledgeBaseStorage.NAMESPACE_NAME + "', which would point it at whatever store its name maps to.");
        }
        // A name-layout knowledge base without an explicit location is stored where
        // its name maps. That location changes - unchecked - when it is renamed, and
        // also when an explicit location is dropped: renaming while keeping the
        // explicit location and then removing it reached the default store of a
        // different name. So does a change of backend or of the server it connects
        // to: the same name maps to that backend's or server's default store, which
        // can be another 6.5.0 knowledge base of the same name there. Any of these
        // moves it to a store of its own, keyed by its id.
        boolean losesExplicitLocation = previous != null && KnowledgeBaseStorage.explicitPhysicalName(previous) != null;
        if (previous != null && !KnowledgeBaseStorage.usesIdNamespace(updated)
                && (!Objects.equals(previous.getName(), updated.getName()) || losesExplicitLocation
                        || KnowledgeBaseStorage.movesServer(previous, updated))
                && KnowledgeBaseStorage.explicitPhysicalName(updated) == null) {
            LOGGER.warnf("Knowledge base %s (was '%s', now '%s') changed its name, backend or server, or dropped its explicit location,"
                    + " while still in the 6.5.0 name layout. It now uses "
                    + "storeNamespace '%s': a store of its own, keyed by its id, rather than the one named after '%s'.",
                    LogSanitizer.sanitize(id), LogSanitizer.sanitize(previous.getName()), LogSanitizer.sanitize(updated.getName()),
                    KnowledgeBaseStorage.NAMESPACE_ID, LogSanitizer.sanitize(updated.getName()));
            updated.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        }
        requireDocumentIndexTransitionAllowed(id, previous, updated);
        boolean becomesDocumentIndex = DocumentIndexEligibility.isDocumentIndex(updated) && !DocumentIndexEligibility.isDocumentIndex(previous);
        String before = previous == null ? null : KnowledgeBaseStorage.explicitPhysicalName(previous);
        String after = KnowledgeBaseStorage.explicitPhysicalName(updated);
        boolean storeTypeChanged = previous != null && !Objects.equals(previous.getStoreType(), updated.getStoreType());
        // Turning the flag on re-checks an unchanged location too: it may be shared
        // with another knowledge base, which a document index may not do.
        if (after != null && (!after.equals(before) || storeTypeChanged || becomesDocumentIndex)) {
            requireUsableExplicitLocation(id, updated);
        }
    }

    /**
     * Who uses a RAG configuration as a workflow step. Optional so the guard can be
     * built with {@code new} (as {@link RestRagStore} does, which hands it on);
     * without it, turning {@code documentIndex} on is refused, because the check it
     * would run cannot be made.
     */
    private Provider<IWorkflowStore> workflowStore;

    @Inject
    void useWorkflowStore(Provider<IWorkflowStore> workflowStore) {
        this.workflowStore = workflowStore;
    }

    /** A flagged configuration must be eligible. */
    private static void requireEligibleIfDocumentIndex(RagConfiguration config) {
        if (!DocumentIndexEligibility.isDocumentIndex(config)) {
            return;
        }
        String reason = DocumentIndexEligibility.ineligibility(config);
        if (reason != null) {
            throw new BadRequestException("documentIndex: " + reason + ".");
        }
    }

    /**
     * The document-index rules of an update — enforced here, at the RAG side, so
     * the separation from agents' knowledge bases holds whichever configuration is
     * edited first:
     * <ul>
     * <li>a flagged configuration must be eligible;</li>
     * <li>once a configuration is a document index it stays one, and its storage —
     * store type, server, layout, location — cannot move: chunks may exist, and an
     * LLM task may name it. Switched off, its users' chunks would sit in a store
     * that agents' retrieval may read; moved, they would be stranded where nothing
     * deletes them. Deleting the configuration does <em>not</em> delete its chunks
     * from a persistent store (only an in-memory store is dropped);</li>
     * <li>nor can its embedding configuration change: its chunks were embedded with
     * the current one, and nothing re-embeds them;</li>
     * <li>it cannot be turned on while a workflow uses the configuration as a RAG
     * step — the workflow side refuses the reverse order — nor while an earlier
     * version of it, in the 6.5.0 name layout, addresses the same explicit
     * location: that version reads the location without the knowledge-base filter,
     * and a search or evaluation may name it.</li>
     * </ul>
     */
    private void requireDocumentIndexTransitionAllowed(String id, RagConfiguration previous, RagConfiguration updated) {
        boolean wasIndex = DocumentIndexEligibility.isDocumentIndex(previous);
        boolean isIndex = DocumentIndexEligibility.isDocumentIndex(updated);
        if (wasIndex && !isIndex) {
            throw new BadRequestException("documentIndex cannot be switched off: this RAG configuration is a document index and may "
                    + "hold users' document chunks. Deleting it does not remove those chunks from a persistent store; remove it from "
                    + "every LLM task's documents.index.rag first.");
        }
        if (wasIndex && (!Objects.equals(KnowledgeBaseStorage.locationKey(id, previous), KnowledgeBaseStorage.locationKey(id, updated))
                || KnowledgeBaseStorage.movesServer(previous, updated))) {
            throw new BadRequestException("The storage of a document index cannot be moved (store type, server, layout or location): "
                    + "the document chunks already written would be left where nothing deletes them.");
        }
        // Compared as configured, as the storage above is: the chunks are prepared
        // text that nothing re-embeds, so vectors of another model would make every
        // search over them meaningless — and an in-memory index would be emptied.
        if (wasIndex && isIndex && !EmbeddingStoreFactory.embeddingSignature(previous).equals(EmbeddingStoreFactory.embeddingSignature(updated))) {
            throw new BadRequestException("The embedding configuration of a document index cannot be changed (provider, model, "
                    + "deployment, endpoint or dimensions): its document chunks were embedded with the current one and are not "
                    + "re-embedded. Create a new document index instead.");
        }
        requireEligibleIfDocumentIndex(updated);
        if (isIndex && !wasIndex) {
            requireLiteralServerParameters(updated);
            requireNoUnfilteredPredecessor(id, updated);
            requireNoWorkflowUses(id);
        }
    }

    /**
     * Refuses the flag when an earlier version of this configuration reads the same
     * explicit location without the knowledge-base filter (the 6.5.0 name layout):
     * a search or an evaluation that names that version ({@code ?version=}) would
     * read every user's document chunks. The flag is per version, the store per id.
     */
    private void requireNoUnfilteredPredecessor(String id, RagConfiguration updated) {
        String location = KnowledgeBaseStorage.explicitPhysicalName(updated);
        if (location == null) {
            return;
        }
        int current;
        try {
            current = ragStore.getCurrentResourceId(id).getVersion();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return;
        } catch (RuntimeException e) {
            throw new IllegalStateException("Could not read the versions of knowledge base " + id
                    + " to check that it may become a document index", e);
        }
        for (int version = 1; version <= current; version++) {
            RagConfiguration earlier;
            try {
                earlier = ragStore.read(id, version);
            } catch (IResourceStore.ResourceNotFoundException e) {
                continue;
            } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                throw new IllegalStateException("Could not read version " + version + " of knowledge base " + id
                        + " to check that it may become a document index", e);
            }
            if (earlier != null && !KnowledgeBaseStorage.filtersRetrieval(earlier)
                    && Objects.equals(earlier.getStoreType(), updated.getStoreType())
                    && sameLocation(updated, location, KnowledgeBaseStorage.explicitPhysicalName(earlier))) {
                throw new BadRequestException("documentIndex cannot be turned on: version " + version + " of this RAG configuration "
                        + "reads the same location without the knowledge-base filter, so a search pinned to it would read users' "
                        + "document chunks. Create a new RAG configuration for the document index instead.");
            }
        }
    }

    /**
     * Whether two explicit names of one store type are the same place in the store,
     * however they are spelled: compared as
     * {@link KnowledgeBaseStorage#collisionKey} compares them (trimmed, case
     * folded, a pgvector table without the default {@code public.} schema), and
     * without double quotes, which an older version may still carry. A match that
     * is none only refuses the flag.
     */
    private static boolean sameLocation(RagConfiguration config, String location, String earlierLocation) {
        if (earlierLocation == null) {
            return false;
        }
        return KnowledgeBaseStorage.collisionKey(config, location.replace("\"", ""))
                .equals(KnowledgeBaseStorage.collisionKey(config, earlierLocation.replace("\"", "")));
    }

    /**
     * A vault reference: resolved from secrets only an administrator writes, so it
     * cannot be repointed by an editor after the save.
     */
    private static final Pattern VAULT_REFERENCE = Pattern.compile("\\$\\{\\s*(?:vault|eddivault)\\s*:[^}$]*}");

    /**
     * A document index's server parameters — host, port, database, URL, connection
     * string — must be written out, or be vault references. A {@code ${vars:...}}
     * value is resolved only when the store is built, and global variables are
     * writable by any editor: changing one would point the index at another server
     * with no change to the configuration, so the move refusal above would never
     * see it, and the chunks already written would stay on the old server where
     * neither re-indexing nor deletion reaches them. Checked when a configuration
     * becomes an index; once it is one, these values cannot change.
     */
    private static void requireLiteralServerParameters(RagConfiguration config) {
        Map<String, String> parameters = config.getStoreParameters();
        if (parameters == null) {
            return;
        }
        for (String name : KnowledgeBaseStorage.serverParameterNames(config.getStoreType())) {
            String value = parameters.get(name);
            if (value != null && VAULT_REFERENCE.matcher(value).replaceAll("").contains("${")) {
                throw new BadRequestException("storeParameters." + name + " of a document index must be written out (or be a ${vault:...} "
                        + "reference), not a ${...} variable: a variable changed later would move the index to another server, away "
                        + "from the document chunks already written there.");
            }
        }
    }

    private void requireNoWorkflowUses(String id) {
        if (workflowStore == null) {
            throw new BadRequestException("documentIndex cannot be turned on here: the workflows that may use this RAG configuration "
                    + "cannot be checked.");
        }
        Map<String, DocumentDescriptor> users = new LinkedHashMap<>();
        try {
            // Every current workflow with a step that names this configuration — any
            // version or none, in any form the workflow save check accepts, since both
            // decide with the same parser.
            for (DocumentDescriptor descriptor : workflowStore.get().getWorkflowDescriptorsWithRagStep(id)) {
                users.putIfAbsent(workflowIdOf(descriptor), descriptor);
            }
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            // Fail closed, like the location scan.
            throw new IllegalStateException("Could not list the workflows that use knowledge base " + id
                    + " to check that it may become a document index", e);
        }
        if (!users.isEmpty()) {
            // Every workflow counts, but only those the caller may view are named: the
            // refusal must not tell an editor what other people's workflows are called.
            List<String> named = new ArrayList<>();
            int hidden = 0;
            for (DocumentDescriptor descriptor : users.values()) {
                if (resourceAccessGuard != null && resourceAccessGuard.canAccess(descriptor, AccessLevel.VIEW)) {
                    named.add(descriptor.getName() != null && !descriptor.getName().isBlank()
                            ? descriptor.getName()
                            : String.valueOf(descriptor.getResource()));
                } else {
                    hidden++;
                }
            }
            if (hidden > 0) {
                named.add(hidden + (hidden == 1 ? " workflow" : " workflows") + " you cannot view");
            }
            throw new BadRequestException("documentIndex cannot be turned on while a workflow uses this RAG configuration as a RAG step "
                    + "(" + String.join(", ", named) + "): a document index is never an agent's knowledge base. Remove the step first.");
        }
    }

    /** The workflow's id, so a workflow found by both lookups counts once. */
    private static String workflowIdOf(DocumentDescriptor descriptor) {
        try {
            IResourceStore.IResourceId resourceId = descriptor.getResource() == null
                    ? null
                    : RestUtilities.extractResourceId(descriptor.getResource());
            if (resourceId != null && resourceId.getId() != null) {
                return resourceId.getId();
            }
        } catch (IllegalArgumentException e) {
            // fall through: counted on its own
        }
        return String.valueOf(descriptor.getResource());
    }

    private void requireUsableExplicitLocation(String selfId, RagConfiguration config) {
        String explicit = KnowledgeBaseStorage.explicitPhysicalName(config);
        if (explicit == null) {
            return;
        }
        String parameter = KnowledgeBaseStorage.physicalNameParameter(config.getStoreType());
        // The location must be written out, not referenced. A ${vars:...} value is
        // resolved only when the store is built — and global variables are writable
        // by any editor — so a reference here could resolve to another knowledge
        // base's table, or to SQL (the pgvector store interpolates the name), after
        // every check below had passed on the reference text. Stored values that
        // already use one are not re-judged; EmbeddingStoreFactory validates what
        // they resolve to.
        if (explicit.contains("${")) {
            throw new BadRequestException("storeParameters." + parameter + " must be a literal name, not a ${...} reference: "
                    + "the location decides which knowledge base's documents an agent reads, so it is checked when it is saved.");
        }
        if ("elasticsearch".equals(config.getStoreType()) && !KnowledgeBaseStorage.isPlainElasticsearchIndex(explicit)) {
            throw new BadRequestException("storeParameters." + parameter + " must name one index (lower-case letters, digits, "
                    + "'_', '-' and '.'): Elasticsearch reads it as an index expression, so wildcards, lists and exclusions "
                    + "would search other indexes.");
        }
        if ("pgvector".equals(config.getStoreType()) && !KnowledgeBaseStorage.isPlainPgIdentifier(explicit)) {
            throw new BadRequestException("storeParameters." + parameter + " must be a plain table name, optionally qualified "
                    + "with a schema (letters, digits, '_' and '$'): the pgvector store puts it into SQL as it is, so quotes, "
                    + "whitespace and punctuation are refused.");
        }
        if (KnowledgeBaseStorage.isReservedName(explicit)) {
            throw new BadRequestException("storeParameters." + parameter + " may not start with '" + KnowledgeBaseStorage.RESERVED_PREFIX
                    + "': EDDI derives every knowledge base's default location from that prefix, so the name could address "
                    + "another knowledge base's store. Choose another name, or omit it to get a location of this knowledge base's own.");
        }
        String ownKey = KnowledgeBaseStorage.collisionKey(config, explicit);
        // For a document index the earlier versions of every other knowledge base
        // count too: a version in the 6.5.0 layout stays searchable by its number and
        // reads its location without the knowledge-base filter, whatever the current
        // version of that knowledge base says.
        for (Occupant other : occupantsOf(ownKey, selfId, DocumentIndexEligibility.isDocumentIndex(config))) {
            // A document index shares its store with nobody, in either direction: a
            // knowledge base in the 6.5.0 layout reads its store unfiltered, and
            // sharing with any other one is no use to an index.
            if (other.documentIndex() || DocumentIndexEligibility.isDocumentIndex(config)) {
                throw new BadRequestException("storeParameters." + parameter + " '" + explicit + "' is already the location of "
                        + "another knowledge base, and a document index shares its location with no other knowledge base. "
                        + "Choose a location of this knowledge base's own.");
            }
            String otherId = other.id();
            if (!resourceAccessGuard.hasAccess(otherId, AccessLevel.EDIT)) {
                throw new BadRequestException("storeParameters." + parameter + " '" + explicit + "' is already the location of "
                        + "another knowledge base, which you cannot edit. Choose a location of this knowledge base's own.");
            }
            LOGGER.infof("Knowledge base %s shares its explicit %s location with knowledge base %s (the caller may edit both)",
                    LogSanitizer.sanitize(selfId == null ? "(new)" : selfId), LogSanitizer.sanitize(parameter),
                    LogSanitizer.sanitize(otherId));
        }
    }

    /** Another knowledge base whose explicit location matches. */
    private record Occupant(String id, boolean documentIndex) {
    }

    /** The other knowledge bases whose explicit location matches. */
    private List<Occupant> occupantsOf(String collisionKey, String selfId, boolean unfilteredEarlierVersions) {
        List<Occupant> matches = new ArrayList<>();
        boolean complete = false;
        for (int page = 0; page < MAX_PAGES; page++) {
            List<DocumentDescriptor> descriptors;
            try {
                // Unrestricted on purpose: a collision with a knowledge base the caller
                // cannot even see is exactly the case to refuse.
                descriptors = documentDescriptorStore.readDescriptors(RAG_DESCRIPTOR_TYPE, null, page, PAGE_SIZE, false);
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
                throw new IllegalStateException("Could not list knowledge bases to check the storage location", e);
            }
            if (descriptors == null || descriptors.isEmpty()) {
                complete = true;
                break;
            }
            for (DocumentDescriptor descriptor : descriptors) {
                Occupant other = occupantOf(descriptor, selfId, collisionKey, unfilteredEarlierVersions);
                if (other != null) {
                    matches.add(other);
                }
            }
            if (descriptors.size() < PAGE_SIZE) {
                complete = true;
                break;
            }
        }
        if (!complete) {
            // Fail closed: a collision with a knowledge base past the scan budget is
            // exactly as unauthorized as one inside it.
            throw new BadRequestException("The explicit storage location could not be checked against every knowledge base (more than "
                    + MAX_PAGES * PAGE_SIZE + " exist). Omit it to get a location of this knowledge base's own.");
        }
        return matches;
    }

    /**
     * Another knowledge base that keeps vectors in the same store location.
     *
     * @param chunkKbId
     *            the tag its chunks carry: equal to the asker's means the two share
     *            their chunks outright (the 6.5.0 name layout, same name)
     */
    public record Sharer(String id, String chunkKbId) {
    }

    /**
     * The scan of the other knowledge bases could not be completed, so it cannot be
     * ruled out that one of them shares the store. Fail closed: a sharer that is
     * not seen is the one whose data is lost.
     */
    public static class SharerScanIncompleteException extends IllegalStateException {

        private final List<String> unreadable;

        public SharerScanIncompleteException(String message, List<String> unreadable) {
            super(message);
            this.unreadable = List.copyOf(unreadable);
        }

        /**
         * The knowledge bases that could not be read or resolved; for the log, not for
         * a client.
         */
        public List<String> unreadable() {
            return unreadable;
        }
    }

    /**
     * {@link #sharersOf(String, RagConfiguration, BiFunction)} with the locations
     * as written.
     */
    public List<Sharer> sharersOf(String selfId, RagConfiguration self) {
        return sharersOf(selfId, self, KnowledgeBaseStorage::vectorSpaceLocation);
    }

    /**
     * Every other knowledge base whose vectors are in the same store location as
     * {@code self}'s — the current version of each is read.
     *
     * @param locator
     *            where a knowledge base's vectors are; the caller passes one that
     *            resolves global variables, so {@code ${vars:host}} and the host it
     *            stands for are one place. It may throw an
     *            {@code IllegalStateException} for one it cannot resolve
     * @throws SharerScanIncompleteException
     *             when a knowledge base could not be read or its location resolved,
     *             or there are too many to list; the unreadable ones are named in
     *             the log (not in the message)
     */
    public List<Sharer> sharersOf(String selfId, RagConfiguration self, BiFunction<String, RagConfiguration, String> locator) {
        String location = locator.apply(selfId, self);
        if (location == null) {
            return List.of();
        }
        List<Sharer> sharers = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        boolean listed = false;
        for (int page = 0; page < MAX_PAGES && !listed; page++) {
            List<DocumentDescriptor> descriptors;
            try {
                descriptors = documentDescriptorStore.readDescriptors(RAG_DESCRIPTOR_TYPE, null, page, PAGE_SIZE, false);
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
                LOGGER.warnf(e, "Could not list the knowledge bases to find those sharing a store location");
                throw new SharerScanIncompleteException("The list of knowledge bases could not be read", List.of());
            }
            if (descriptors == null || descriptors.isEmpty()) {
                listed = true;
                break;
            }
            for (DocumentDescriptor descriptor : descriptors) {
                IResourceStore.IResourceId resourceId;
                try {
                    resourceId = descriptor == null || descriptor.getResource() == null
                            ? null
                            : RestUtilities.extractResourceId(descriptor.getResource());
                } catch (IllegalArgumentException e) {
                    continue;
                }
                if (resourceId == null || resourceId.getId() == null || resourceId.getId().equals(selfId)) {
                    continue;
                }
                try {
                    // The current version from the resource store, not the descriptor's,
                    // as in occupantOf: an update stores the new version before its
                    // descriptor follows, and a descriptor left behind would compare the
                    // knowledge base's previous location and miss that it now shares this
                    // one. A current version that cannot be told is unreadable (fail closed).
                    IResourceStore.IResourceId current = ragStore.getCurrentResourceId(resourceId.getId());
                    if (current == null || current.getVersion() == null) {
                        throw new IllegalStateException("no current version");
                    }
                    RagConfiguration other = ragStore.read(resourceId.getId(), current.getVersion());
                    if (location.equals(locator.apply(resourceId.getId(), other))) {
                        String tag;
                        try {
                            tag = KnowledgeBaseStorage.chunkKbId(resourceId.getId(), other);
                        } catch (IllegalArgumentException e) {
                            tag = null;
                        }
                        sharers.add(new Sharer(resourceId.getId(), tag));
                    }
                } catch (IResourceStore.ResourceNotFoundException e) {
                    // Deleted since it was listed: it keeps nothing there.
                } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                    LOGGER.warnf("Knowledge base %s could not be read or resolved while looking for knowledge bases that share a store "
                            + "location: %s", LogSanitizer.sanitize(resourceId.getId()), LogSanitizer.sanitize(String.valueOf(e.getMessage())));
                    unreadable.add(resourceId.getId());
                }
            }
            if (descriptors.size() < PAGE_SIZE) {
                listed = true;
            }
        }
        if (!listed) {
            throw new SharerScanIncompleteException("More than " + MAX_PAGES * PAGE_SIZE + " knowledge bases exist", List.of());
        }
        if (!unreadable.isEmpty()) {
            throw new SharerScanIncompleteException(unreadable.size() + " knowledge base(s) could not be read", unreadable);
        }
        return sharers;
    }

    /**
     * @param unfilteredEarlierVersions
     *            also match an earlier version of the other knowledge base that
     *            reads this location without the knowledge-base filter
     */
    private Occupant occupantOf(DocumentDescriptor descriptor, String selfId, String collisionKey, boolean unfilteredEarlierVersions) {
        if (descriptor == null || descriptor.getResource() == null) {
            return null;
        }
        IResourceStore.IResourceId resourceId;
        try {
            resourceId = RestUtilities.extractResourceId(descriptor.getResource());
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (resourceId == null || resourceId.getId() == null || resourceId.getId().equals(selfId)) {
            return null;
        }
        try {
            // The current version from the resource store, not the descriptor's: an
            // update stores the new version before its descriptor follows, and a
            // descriptor left behind would report an index as an ordinary knowledge
            // base whose location may be shared.
            IResourceStore.IResourceId current = ragStore.getCurrentResourceId(resourceId.getId());
            if (current == null || current.getVersion() == null) {
                throw new IllegalStateException("no current version");
            }
            RagConfiguration other = ragStore.read(resourceId.getId(), current.getVersion());
            String explicit = KnowledgeBaseStorage.explicitPhysicalName(other);
            if (explicit != null && KnowledgeBaseStorage.collisionKey(other, explicit).equals(collisionKey)) {
                return new Occupant(resourceId.getId(), DocumentIndexEligibility.isDocumentIndex(other));
            }
            if (unfilteredEarlierVersions) {
                for (int version = 1; version < current.getVersion(); version++) {
                    RagConfiguration earlier;
                    try {
                        earlier = ragStore.read(resourceId.getId(), version);
                    } catch (IResourceStore.ResourceNotFoundException e) {
                        continue; // not kept: nothing can be pinned to it
                    }
                    String earlierExplicit = earlier == null ? null : KnowledgeBaseStorage.explicitPhysicalName(earlier);
                    if (earlierExplicit != null && !KnowledgeBaseStorage.filtersRetrieval(earlier)
                            && KnowledgeBaseStorage.collisionKey(earlier, earlierExplicit.replace("\"", "")).equals(collisionKey)) {
                        return new Occupant(resourceId.getId(), false);
                    }
                }
            }
            return null;
        } catch (IResourceStore.ResourceNotFoundException e) {
            // Deleted since it was listed: it no longer owns a location.
            LOGGER.debugf("Skipping knowledge base %s in the storage collision check: %s", LogSanitizer.sanitize(resourceId.getId()),
                    e.getMessage());
            return null;
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            // Fail closed, like a scan past its page budget: the knowledge base that
            // cannot be read may be the very one that owns this location.
            throw new IllegalStateException("Could not read knowledge base " + resourceId.getId()
                    + " to check the explicit storage location against it", e);
        }
    }
}
