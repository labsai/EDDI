/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.descriptors.mongo;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.changes.ConfigChangeRecorder;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.datastore.DescriptorStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.security.spaces.AccessScope;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.utils.RestUtilities;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

import static ai.labs.eddi.datastore.IResourceStore.*;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The configuration descriptor store, on both backends. Every write records a
 * row in the configuration change log through {@link ConfigChangeRecorder} once
 * it has succeeded (see {@link IDocumentDescriptorStore} for the
 * {@link ChangeKind} contract).
 *
 * @author ginccc
 */
@ApplicationScoped
public class DocumentDescriptorStore implements IDocumentDescriptorStore {
    private static final Logger LOGGER = Logger.getLogger(DocumentDescriptorStore.class);

    private final DescriptorStore<DocumentDescriptor> descriptorStore;
    private final ConfigChangeRecorder recorder;

    @Inject
    public DocumentDescriptorStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder, ConfigChangeRecorder recorder) {
        descriptorStore = new DescriptorStore<>(storageFactory, documentBuilder, DocumentDescriptor.class);
        this.recorder = recorder;
    }

    @Override
    public List<DocumentDescriptor> readDescriptors(String type, String filter, Integer index, Integer limit, boolean includeDeleted)
            throws ResourceStoreException, ResourceNotFoundException {

        return descriptorStore.readDescriptors(type, filter, index, limit, includeDeleted);
    }

    @Override
    public List<DocumentDescriptor> readDescriptors(String type, String filter, Integer index, Integer limit, boolean includeDeleted,
                                                    AccessScope scope)
            throws ResourceStoreException, ResourceNotFoundException {

        var accessRestriction = scope == null ? null : scope.toQueryFilters();
        var spaceRestriction = scope == null ? null : scope.toNarrowingFilter();
        return descriptorStore.readDescriptors(type, filter, index, limit, includeDeleted, accessRestriction, spaceRestriction);
    }

    @Override
    public DocumentDescriptor readCurrentDescriptor(String resourceId) throws ResourceStoreException, ResourceNotFoundException {
        var currentId = descriptorStore.getCurrentResourceId(resourceId);
        return descriptorStore.readDescriptor(resourceId, currentId.getVersion());
    }

    @Override
    public DocumentDescriptor readDescriptor(String resourceId, Integer version) throws ResourceStoreException, ResourceNotFoundException {

        return descriptorStore.readDescriptor(resourceId, version);
    }

    @Override
    public DocumentDescriptor readDescriptorWithHistory(String resourceId, Integer version) throws ResourceStoreException, ResourceNotFoundException {

        return descriptorStore.readDescriptorWithHistory(resourceId, version);
    }

    @Override
    public Integer updateDescriptor(String resourceId, Integer version, DocumentDescriptor descriptor, ChangeKind kind)
            throws ResourceStoreException, ResourceModifiedException, ResourceNotFoundException {

        requireOwnShape(resourceId, descriptor);
        Integer updated = descriptorStore.updateDescriptor(resourceId, version, stored -> withStoredState(descriptor, stored));
        recorder.record(kind, descriptor.getResource(), kind == ChangeKind.UPDATE ? previousVersion(descriptor.getResource()) : null);
        return updated;
    }

    @Override
    public void recordChange(URI resource, ChangeKind kind) {
        recorder.record(kind, resource, kind == ChangeKind.UPDATE ? previousVersion(resource) : null);
    }

    @Override
    public void setDescriptor(String resourceId, Integer version, DocumentDescriptor descriptor, ChangeKind kind)
            throws ResourceStoreException, ResourceNotFoundException {

        requireOwnShape(resourceId, descriptor);
        descriptorStore.rewriteDescriptor(resourceId, version, stored -> withStoredState(descriptor, stored));
        // Recorded first: the flag has landed, whatever carrying it on does.
        recorder.record(kind, descriptor.getResource(), null);
        if (descriptor.isDeleted()) {
            flagLaterVersionsDeleted(resourceId, version);
        }
    }

    /**
     * Carries the deleted flag to a descriptor version promoted past
     * {@code flagged} after the delete read its version: without it the flag lands
     * on a history row and the resource stays listed. A promotion that starts after
     * this reads the flag from the row it supersedes ({@link #withStoredState}).
     */
    private void flagLaterVersionsDeleted(String resourceId, Integer flagged)
            throws ResourceStoreException, ResourceNotFoundException {
        int done = flagged;
        for (int current = descriptorStore.getCurrentResourceId(resourceId).getVersion(); current > done; current = descriptorStore
                .getCurrentResourceId(resourceId).getVersion()) {
            descriptorStore.rewriteDescriptor(resourceId, current, stored -> {
                stored.setDeleted(true);
                return stored;
            });
            done = current;
        }
    }

    @Override
    public DocumentDescriptor modifyDescriptor(String resourceId, Integer version, UnaryOperator<DocumentDescriptor> change, ChangeKind kind)
            throws ResourceStoreException, ResourceModifiedException, ResourceNotFoundException {

        AtomicBoolean foreign = new AtomicBoolean();
        DocumentDescriptor written = descriptorStore.modifyDescriptor(resourceId, version, stored -> {
            foreign.set(isConversationDescriptor(stored));
            return foreign.get() ? null : change.apply(stored);
        });
        if (foreign.get()) {
            throw foreignShape(resourceId);
        }
        if (written != null) {
            recorder.record(kind, written.getResource(), null);
        }
        return written;
    }

    /**
     * {@code written} with the owner, space, visibility and grants of
     * {@code stored}, the row it replaces: what the caller carries of them was read
     * earlier, and a revoke or a GDPR erasure since must not be undone. Only
     * {@link #modifyDescriptor} changes them. A stored deleted flag stays too: a
     * save that read the descriptor before a delete must not bring the resource
     * back into the listings.
     */
    private static DocumentDescriptor withStoredState(DocumentDescriptor written, DocumentDescriptor stored) {
        written.setDeleted(written.isDeleted() || stored.isDeleted());
        written.setOwnerId(stored.getOwnerId());
        written.setSpaceId(stored.getSpaceId());
        written.setVisibility(stored.getVisibility());
        written.setGrants(stored.getGrants());
        if (written.getAccessIndex() != null || stored.getAccessIndex() != null) {
            DescriptorAccess.rebuildIndex(written);
        }
        return written;
    }

    /**
     * Refuses to write a conversation descriptor through the configuration shape.
     * <p>
     * Both kinds live in the one {@code descriptors} collection and a write here
     * replaces the whole document, so a conversation descriptor read as a
     * {@link DocumentDescriptor} and written back lost everything that shape does
     * not model — {@code userId}, {@code agentResource}, {@code environment},
     * {@code conversationState} — and with the owner gone the conversation was open
     * to every caller. Conversation descriptors are written through
     * {@code IConversationDescriptorStore}, which models all of them. This is the
     * last line behind the REST layer's own refusal, so that no future caller of
     * this store can repeat the strip.
     */
    private static void requireOwnShape(String resourceId, DocumentDescriptor descriptor) throws ResourceStoreException {
        if (isConversationDescriptor(descriptor)) {
            throw foreignShape(resourceId);
        }
    }

    private static boolean isConversationDescriptor(DocumentDescriptor descriptor) {
        return descriptor != null && descriptor.getResource() != null
                && descriptor.getResource().toString().startsWith(IConversationDescriptorStore.resourceUri);
    }

    private static ResourceStoreException foreignShape(String resourceId) {
        return new ResourceStoreException("Refusing to write the descriptor of conversation " + resourceId
                + " through the configuration descriptor store: it would drop the fields only a conversation descriptor has, "
                + "its owner among them");
    }

    @Override
    public void createDescriptor(String resourceId, Integer version, DocumentDescriptor descriptor, ChangeKind kind)
            throws ResourceStoreException {

        descriptorStore.createDescriptor(resourceId, version, descriptor);
        recorder.record(kind, descriptor.getResource(), null);
    }

    @Override
    public IResourceId getCurrentResourceId(String id) throws ResourceNotFoundException {
        return descriptorStore.getCurrentResourceId(id);
    }

    @Override
    public void deleteDescriptor(String resourceId, Integer version, ChangeKind kind)
            throws ResourceNotFoundException, ResourceModifiedException {

        URI described = kind == ChangeKind.NONE ? null : describedResource(resourceId, version);
        descriptorStore.deleteDescriptor(resourceId, version);
        recordRemoval(kind, resourceId, described);
    }

    @Override
    public void deleteAllDescriptor(String resourceId, ChangeKind kind) {
        URI described = kind == ChangeKind.NONE ? null : describedResource(resourceId, null);
        descriptorStore.deleteAllDescriptor(resourceId);
        recordRemoval(kind, resourceId, described);
    }

    /**
     * The resource URI a descriptor names, read before it is removed, or
     * {@code null} when it cannot be read: a removal is still recorded without it.
     *
     * @param version
     *            the descriptor version, or {@code null} for the current one
     */
    private URI describedResource(String resourceId, Integer version) {
        try {
            Integer v = version != null ? version : descriptorStore.getCurrentResourceId(resourceId).getVersion();
            DocumentDescriptor descriptor = descriptorStore.readDescriptorWithHistory(resourceId, v);
            return descriptor == null ? null : descriptor.getResource();
        } catch (ResourceStoreException | ResourceNotFoundException | RuntimeException e) {
            LOGGER.debugf("No descriptor to name the removed resource %s: %s", sanitize(resourceId), e.getMessage());
            return null;
        }
    }

    private void recordRemoval(ChangeKind kind, String resourceId, URI described) {
        if (described != null) {
            recorder.record(kind, described, null);
        } else {
            // The descriptor could not be read, so its version says nothing about the
            // resource's: recorded without one.
            recorder.record(kind, null, resourceId, null, null);
        }
    }

    /** For an update, the resource version it started from. */
    private static Integer previousVersion(URI resource) {
        if (resource == null) {
            return null;
        }
        try {
            IResourceId id = RestUtilities.extractResourceId(resource);
            return id == null || id.getVersion() == null || id.getVersion() <= 1 ? null : id.getVersion() - 1;
        } catch (RuntimeException e) {
            // Recording must never fail a write that already succeeded.
            return null;
        }
    }

    @Override
    public long rewriteMatching(Map<String, ? extends Collection<String>> fieldValues, UnaryOperator<DocumentDescriptor> rewrite)
            throws ResourceStoreException {
        // Conversation descriptors share the collection: never rewritten through this
        // shape, for the reason requireOwnShape gives.
        return descriptorStore.rewriteMatching(fieldValues,
                descriptor -> descriptor == null || isConversationDescriptor(descriptor) ? null : rewrite.apply(descriptor));
    }

    @Override
    public List<DocumentDescriptor> findByOriginId(String originId) throws ResourceStoreException, ResourceNotFoundException {
        return descriptorStore.findByOriginId(originId);
    }
}
