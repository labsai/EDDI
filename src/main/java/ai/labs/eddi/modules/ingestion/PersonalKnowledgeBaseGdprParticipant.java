/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.approvals.IKnowledgeBaseApprovalStore;
import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApproval;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Erases and exports the knowledge bases only one person may read.
 *
 * <p>
 * Such a knowledge base is held first, so that nobody can write to it. Then
 * what it holds is removed, and every stored version of its configuration is
 * replaced by an empty one without an owner. The id stays, because a workflow
 * that names a missing knowledge base no longer deploys. The person stays
 * recorded until the last removal succeeded, so a failed erasure can be
 * repeated.
 * <p>
 * One thing does not fail the erasure: a vector store whose vault secret is
 * granted to particular agents only. Knowledge-base work may not use that
 * secret, so nothing connects; the removal is put on record and made as soon as
 * the grant allows it. Every removal owed for a personal knowledge base is
 * recorded with a keyed token of its owner, whoever records it and when, so the
 * erasure's own answer names each of them as outstanding
 * ({@link #eraseReporting}), and so does every repeated erasure until the
 * content is gone. {@link #reviewItems} lists the knowledge bases that are owed
 * one as a whole, whoever they belonged to, and those owed one on a record that
 * does not say whose they were.
 */
@ApplicationScoped
public class PersonalKnowledgeBaseGdprParticipant implements IGdprParticipant {

    private static final String RAG_DESCRIPTOR_TYPE = "ai.labs.rag";
    private static final int PAGE_SIZE = 500;
    /** One click each: nobody reaches it. */
    static final int MAX_EXPORTED_APPROVALS = 100_000;

    /** What clears a removal that waits for somebody who may open the store. */
    private static final String BY_HAND_STEP = "Nothing retries this: an administrator repeats the permanent delete (DELETE "
            + "/ragstore/rags/{id}?version=1&permanent=true with that id), which removes them and drops this item, also when they were "
            + "already deleted in the store.";

    /** What a removal waits for that EDDI makes by itself. */
    private static final String RETRY_STEP = "the last attempt at its vector store or file store failed, or the vault could not be "
            + "asked. The removal is on record and EDDI retries it by itself; the server log says why it failed. If the store's parameters "
            + "lead to another store by now, restore them first." + RagSourceIngestionService.CHECK_ACCESS_LIST;

    /** The user directory entry waits for every one of these removals. */
    private static final String THEN_REPEAT = " Once the removal is made, this item is done; then repeat the erasure to complete it.";

    private final IRagStore ragStore;
    private final IDocumentDescriptorStore descriptorStore;
    private final RagSourceIngestionService sources;

    @Inject
    public PersonalKnowledgeBaseGdprParticipant(IRagStore ragStore, IDocumentDescriptorStore descriptorStore,
            RagSourceIngestionService sources) {
        this.ragStore = ragStore;
        this.descriptorStore = descriptorStore;
        this.sources = sources;
    }

    /** Null when built by hand, where a person has approved nothing. */
    private IKnowledgeBaseApprovalStore approvals;

    @Inject
    void useApprovals(IKnowledgeBaseApprovalStore approvalStore) {
        this.approvals = approvalStore;
    }

    @Override
    public String name() {
        return "personalKnowledgeBases";
    }

    @Override
    public long erase(String userId) throws Exception {
        return eraseReporting(userId).removed();
    }

    @Override
    public Erased eraseReporting(String userId) throws Exception {
        long erased = 0;
        if (approvals != null) {
            // By person, not by knowledge base: the row names them, and one of a
            // knowledge base that is long gone would be found by nothing else.
            approvals.deleteByOwner(userId);
        }
        List<String> failed = new ArrayList<>();
        for (Map.Entry<String, RagConfiguration> owned : ownedBy(userId).entrySet()) {
            try {
                // Before anything is removed or put on record: nobody's from here on, so a
                // run in flight keeps nothing more, no save adds a source, and a removal
                // made later meets nothing newer.
                ragStore.holdForErasure(owned.getKey(), userId);
                // Of what is stored now: a save could add a source before the hold.
                RagConfiguration held = ragStore.readNewestIncludingDeleted(owned.getKey());
                Set<RagSourceIngestionService.OwedAt> owedAt = sources.eraseContent(owned.getKey(), held != null ? held : owned.getValue());
                // After the slow part: a save finished just before the hold may still be
                // writing its descriptor, with the name it read before.
                blankDescriptor(owned.getKey());
                if (!owedAt.isEmpty()) {
                    // Before the person's name goes, for a record written before removals
                    // were recorded with the link.
                    sources.linkOwedRemovalsTo(owned.getKey(), userId);
                }
                // Last, once everything is gone: afterwards nothing names the person.
                ragStore.blankForErasure(owned.getKey());
                erased++;
            } catch (Exception e) {
                failed.add(owned.getKey() + " (" + e.getClass().getSimpleName() + ")");
            }
        }
        if (approvals != null) {
            // Again: until its knowledge base was held, the person could still approve.
            // One stored after this is removed by the approving request itself, which
            // reads the knowledge base once more and finds it held or gone.
            approvals.deleteByOwner(userId);
        }
        // Read from the records, so this erasure's debts, those of an earlier one and
        // those of a permanent delete are answered the same way.
        List<String> outstanding = new ArrayList<>();
        sources.knowledgeBasesOwedTo(userId).forEach((id, reasons) -> reasons.forEach(reason -> outstanding.add(outstandingItem(id, reason))));
        if (!failed.isEmpty()) {
            throw new PartlyErasedException("Personal knowledge bases not fully erased: " + String.join(", ", failed), outstanding, null);
        }
        return new Erased(erased, outstanding);
    }

    private static String outstandingItem(String id, RagSourceIngestionService.WaitsFor reason) {
        return switch (reason) {
            case GRANT -> "the vectors of knowledge base " + id + " are still in its vector store, because the store "
                    + "secret's vault grant does not allow knowledge-base maintenance. An administrator opens the grant "
                    + "(allowedAgents [\"*\"]) and EDDI removes them by itself." + RagSourceIngestionService.NARROW_GRANT_AGAIN + THEN_REPEAT;
            case PERMITTED_CALLER -> "the vectors of knowledge base " + id + " are still in its vector store, because whoever deleted it "
                    + "is no member of the space whose secret the store uses. " + BY_HAND_STEP + THEN_REPEAT;
            case RETRY -> "content of knowledge base " + id + " is not removed yet: " + RETRY_STEP + THEN_REPEAT;
        };
    }

    /** The sentence of a review item for one thing its removals wait for. */
    private static String reviewSentence(RagSourceIngestionService.WaitsFor reason) {
        return switch (reason) {
            case GRANT -> " Vectors are still in a vector store whose secret's vault grant does not allow knowledge-base maintenance. Open the "
                    + "grant (allowedAgents [\"*\"]) and EDDI removes them by itself." + RagSourceIngestionService.NARROW_GRANT_AGAIN;
            case PERMITTED_CALLER -> " " + BY_HAND_STEP;
            case RETRY -> " Content is still stored: " + RETRY_STEP;
        };
    }

    /**
     * The name in the listing was the person's own words too, and every earlier
     * version of the descriptor still holds them.
     */
    private void blankDescriptor(String id) throws Exception {
        int newest;
        try {
            newest = descriptorStore.getCurrentResourceId(id).getVersion();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return; // Nothing listed, nothing to rename.
        }
        for (int version = 1; version <= newest; version++) {
            DocumentDescriptor descriptor;
            try {
                descriptor = descriptorStore.readDescriptor(id, version);
            } catch (IResourceStore.ResourceNotFoundException e) {
                continue;
            }
            if (descriptor == null) {
                continue;
            }
            descriptor.setName("Erased personal knowledge base");
            descriptor.setDescription("");
            descriptorStore.setDescriptor(id, version, descriptor, ChangeKind.NONE);
        }
    }

    /**
     * The knowledge bases whose vectors are still in their store because the vault
     * grant refused the removal, the last attempt failed, or whoever deleted them
     * may not open it. And those with a removal on record that is not linked to its
     * owner. Read from the removals on record, which name no person: every such
     * knowledge base of the deployment is listed, whoever it belonged to.
     */
    @Override
    public List<String> reviewItems(String userId) throws Exception {
        List<String> items = new ArrayList<>(sources.knowledgeBasesOwedByHand().stream()
                .map(id -> "knowledge base " + id + " (deleted; its vectors are still in its vector store, because whoever deleted it is no "
                        + "member of the space whose secret the store uses. " + BY_HAND_STEP + " The removals on record name no person, so "
                        + "this entry may be about another person's knowledge base)")
                .toList());
        sources.knowledgeBasesOwedARemoval().stream()
                .forEach(id -> {
                    Set<RagSourceIngestionService.WaitsFor> reasons = sources.owedRemovalsWaitFor(id);
                    if (!reasons.isEmpty()) { // Otherwise removed since the ids were read.
                        items.add("knowledge base " + id + " (erased; not everything of it is removed yet."
                                + reasons.stream().map(PersonalKnowledgeBaseGdprParticipant::reviewSentence).collect(Collectors.joining())
                                + " The removals on record name no person, so this entry may belong to another "
                                + "person's earlier erasure or to a deleted knowledge base)");
                    }
                });
        sources.knowledgeBasesOwedUnlinked().stream()
                .map(id -> "knowledge base " + id + " (deleted or erased; what one of its sources ingested is still to be removed, and the "
                        + "record does not say whose knowledge base it was. EDDI retries the removal by itself. When it stays listed, the "
                        + "server log says for this id what an administrator has to do: open the store secret's vault grant "
                        + "(allowedAgents [\"*\"]) until the removal is made and narrow it again, make the store reachable, or restore the store parameters the removal was recorded "
                        + "with. It may be another person's knowledge base, or one that was shared)")
                .forEach(items::add);
        return items;
    }

    @Override
    public Object export(String userId) throws Exception {
        List<Map<String, Object>> held = new ArrayList<>();
        // One more than is listed, to tell whether there are more.
        List<KnowledgeBaseApproval> given = approvals == null ? List.of() : approvals.findByOwner(userId, MAX_EXPORTED_APPROVALS + 1);
        boolean more = given.size() > MAX_EXPORTED_APPROVALS;
        Map<String, List<Map<String, Object>>> approved = perKnowledgeBase(more ? given.subList(0, MAX_EXPORTED_APPROVALS) : given);
        for (Map.Entry<String, RagConfiguration> owned : ownedBy(userId).entrySet()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("knowledgeBaseId", owned.getKey());
            entry.put("name", owned.getValue().getName());
            entry.put("sources", owned.getValue().getSources());
            List<Map<String, Object>> agents = approved.remove(owned.getKey());
            if (agents != null) {
                entry.put("approvedAgents", agents);
            }
            held.add(entry);
        }
        approved.forEach((id, agents) -> held.add(new LinkedHashMap<>(Map.of("knowledgeBaseId", id, "approvedAgents", agents))));
        if (more) {
            held.add(Map.of("moreApprovedAgents", "Only the newest " + MAX_EXPORTED_APPROVALS + " approvals of agents are listed here; there are "
                    + "more."));
        }
        return held.isEmpty() ? null : held;
    }

    /** The agent versions the person approved, per knowledge base. */
    private static Map<String, List<Map<String, Object>>> perKnowledgeBase(List<KnowledgeBaseApproval> given) {
        Map<String, List<Map<String, Object>>> approved = new LinkedHashMap<>();
        for (KnowledgeBaseApproval approval : given) {
            Map<String, Object> agent = new LinkedHashMap<>();
            agent.put("agentId", approval.agentId());
            agent.put("agentVersion", approval.agentVersion());
            agent.put("approvedAt", String.valueOf(approval.approvedAt()));
            approved.computeIfAbsent(approval.ragId(), id -> new ArrayList<>()).add(agent);
        }
        return approved;
    }

    /** Deleted ones included: their last version still names the person. */
    private Map<String, RagConfiguration> ownedBy(String userId) throws Exception {
        Set<String> ids = new LinkedHashSet<>();
        for (int page = 0;; page++) {
            List<DocumentDescriptor> descriptors = descriptorStore.readDescriptors(RAG_DESCRIPTOR_TYPE, null, page, PAGE_SIZE, true);
            if (descriptors == null || descriptors.isEmpty()) {
                break;
            }
            for (DocumentDescriptor descriptor : descriptors) {
                IResourceStore.IResourceId id = descriptor.getResource() == null ? null : RestUtilities.extractResourceId(descriptor.getResource());
                if (id != null && id.getId() != null) {
                    ids.add(id.getId());
                }
            }
            if (descriptors.size() < PAGE_SIZE) {
                break;
            }
        }
        Map<String, RagConfiguration> owned = new LinkedHashMap<>();
        for (String id : ids) {
            RagConfiguration newest = ragStore.readNewestIncludingDeleted(id);
            if (KnowledgeBaseAudience.isOwnedBy(newest, userId) || KnowledgeBaseAudience.isBeingErasedFor(newest, userId)) {
                owned.put(id, newest);
            }
        }
        return owned;
    }
}
