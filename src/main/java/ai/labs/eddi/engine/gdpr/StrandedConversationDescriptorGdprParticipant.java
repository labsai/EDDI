/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Erases and exports the descriptors (title, times) of conversations whose
 * memory is gone. {@link GdprComplianceService} finds a person's conversations
 * by their memories, so it does not reach these.
 * <p>
 * A descriptor belongs to the person when it is a conversation's, names exactly
 * that user id as the conversation's user, and no memory is stored for it.
 * While there is one, the memory decides whose conversation it is. Who created
 * the descriptor or who can read it does not matter.
 *
 * @since 6.5.0
 */
@ApplicationScoped
public class StrandedConversationDescriptorGdprParticipant implements IGdprParticipant {

    /** Conversations looked up at once. */
    static final int BATCH_SIZE = 500;

    /** An export carries at most this many. */
    static final int MAX_EXPORTED = 1_000;

    private final IConversationDescriptorStore descriptorStore;
    private final IConversationMemoryStore memoryStore;

    @Inject
    public StrandedConversationDescriptorGdprParticipant(IConversationDescriptorStore descriptorStore, IConversationMemoryStore memoryStore) {
        this.descriptorStore = descriptorStore;
        this.memoryStore = memoryStore;
    }

    @Override
    public String name() {
        return "strandedConversationDescriptors";
    }

    @Override
    public long erase(String userId) throws IResourceStore.ResourceStoreException {
        List<String> ids = List.copyOf(descriptorStore.findIdsByUserId(userId));
        long deleted = 0;
        long failed = 0;
        Exception cause = null;
        for (int from = 0; from < ids.size(); from += BATCH_SIZE) {
            for (String id : withoutMemory(ids, from)) {
                try {
                    if (isConversationOf(userId, descriptorStore.readNewestFromPrimary(id))) {
                        descriptorStore.deleteAllDescriptor(id);
                        deleted++;
                    }
                } catch (Exception e) {
                    // The others are deleted all the same; the step fails below.
                    failed++;
                    cause = e;
                }
            }
        }
        if (failed > 0) {
            throw new IResourceStore.ResourceStoreException(
                    failed + " conversation descriptor(s) could not be deleted, " + deleted + " were; run the erasure again", cause);
        }
        return deleted;
    }

    @Override
    public Object export(String userId) throws IResourceStore.ResourceStoreException {
        List<String> ids = List.copyOf(descriptorStore.findIdsByUserId(userId));
        List<Map<String, Object>> held = new ArrayList<>();
        // One more than the cap, to know whether the cap cut anything off.
        for (int from = 0; from < ids.size() && held.size() <= MAX_EXPORTED; from += BATCH_SIZE) {
            for (String id : withoutMemory(ids, from)) {
                ConversationDescriptor descriptor = descriptorStore.readNewestFromPrimary(id);
                if (isConversationOf(userId, descriptor)) {
                    held.add(exported(id, descriptor));
                }
            }
        }
        if (held.isEmpty()) {
            return null;
        }
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("conversations", held.stream().limit(MAX_EXPORTED).toList());
        section.put(UserDataExport.SECTION_TRUNCATED, held.size() > MAX_EXPORTED);
        return section;
    }

    private List<String> withoutMemory(List<String> ids, int from) throws IResourceStore.ResourceStoreException {
        List<String> batch = ids.subList(from, Math.min(from + BATCH_SIZE, ids.size()));
        Set<String> withMemory = memoryStore.existingConversationIds(batch);
        return batch.stream().filter(id -> !withMemory.contains(id)).toList();
    }

    private static boolean isConversationOf(String userId, ConversationDescriptor descriptor) {
        return descriptor != null && userId.equals(descriptor.getUserId()) && descriptor.getResource() != null
                && descriptor.getResource().toString().startsWith(IConversationDescriptorStore.resourceUri);
    }

    private static Map<String, Object> exported(String id, ConversationDescriptor descriptor) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("conversationId", id);
        entry.put("title", descriptor.getTitle());
        entry.put("pinned", descriptor.isPinned());
        entry.put("agentName", descriptor.getAgentName());
        entry.put("createdOn", descriptor.getCreatedOn());
        entry.put("lastModifiedOn", descriptor.getLastModifiedOn());
        return entry;
    }
}
