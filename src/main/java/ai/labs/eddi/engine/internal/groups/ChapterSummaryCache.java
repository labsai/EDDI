/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.SharedTaskList.ChapterTask;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.SummaryCacheKey;
import ai.labs.eddi.utils.LogSanitizer;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The {@code SUMMARY} cache of a {@code documentSplit}'s chapter results (WP
 * 3.3): a chapter result is stored as a {@code SUMMARY} derived blob on the
 * document's root under its {@link SummaryCacheKey}, and looked up there before
 * the chapter's task runs — so a repeat of the same run costs no member turn.
 * <ul>
 * <li><b>Owner-scoped by construction.</b> The lookup is on the root the task's
 * file part names, as the discussion may read it; a derived blob belongs to its
 * root's owner. Two users who uploaded the same bytes have two roots and share
 * nothing (invariant I4).</li>
 * <li><b>Only a known producer is cached.</b> The key names the member agent's
 * version and its model, so a member whose version or model is not known — a
 * GROUP member, a HUMAN one, an agent with no LLM task — is neither looked up
 * nor stored.</li>
 * <li><b>Never in the way.</b> A lookup that fails is a miss and a store that
 * fails (a derived cap, a quota) is logged: neither fails the chapter.</li>
 * </ul>
 * Nothing from the document — titles, results — is written to a log line.
 *
 * @since 6.7.0
 */
public class ChapterSummaryCache {

    private static final Logger LOGGER = Logger.getLogger(ChapterSummaryCache.class);

    static final String MIME = "text/plain";
    static final String FILE_NAME = "chapter-summary.txt";

    /**
     * What produces a member's turns: the version of the agent that answers, and
     * {@code <type>/<model>} of its model.
     */
    public record Producer(int agentVersion, String model) {
    }

    /** The producer of a member agent's turns, or empty when not known. */
    @FunctionalInterface
    public interface ProducerLookup {
        Optional<Producer> of(String agentId);
    }

    private final Supplier<IAttachmentStore> store;
    private final ProducerLookup producers;

    /**
     * @param store
     *            the attachment store, read lazily; may supply {@code null} (no
     *            cache)
     * @param producers
     *            the members' producers; {@code null} knows none (no cache)
     */
    public ChapterSummaryCache(Supplier<IAttachmentStore> store, ProducerLookup producers) {
        this.store = store;
        this.producers = producers;
    }

    /**
     * The key {@code task}'s result is cached under when {@code member} produces
     * it, or empty when it cannot be cached.
     * <p>
     * {@code memberInput} is the text the member is given for the turn: it carries
     * the discussion question and any dependency results, so it is part of the key
     * — an entry made for one question is never found by a discussion that asks
     * another. Without it the turn's input is unknown and nothing is cached.
     */
    public Optional<SummaryCacheKey> keyFor(GroupMember member, ChapterTask chapter, TaskItem task, String memberInput) {
        if (memberInput == null || member == null || member.agentId() == null || member.memberType() == MemberType.GROUP
                || member.memberType() == MemberType.HUMAN
                || chapter == null || chapter.splitHash() == null || chapter.pages() == null || task == null || task.description() == null
                || rootRefOf(task) == null || producers == null) {
            return Optional.empty();
        }
        Optional<Producer> producer;
        try {
            producer = producers.of(member.agentId());
        } catch (RuntimeException e) {
            producer = Optional.empty();
        }
        if (producer == null || producer.isEmpty() || producer.get().model() == null || producer.get().model().isBlank()) {
            return Optional.empty();
        }
        return Optional
                .of(SummaryCacheKey.forMember(chapter.splitHash(), chapter.pages(), task.description() + "\n\u0000\n" + memberInput, member.agentId(),
                        producer.get().agentVersion(), producer.get().model()));
    }

    /** The root the chapter task's file part names, or {@code null}. */
    static String rootRefOf(TaskItem task) {
        if (task == null || task.attachments().isEmpty()) {
            return null;
        }
        AttachmentSelector part = task.attachments().getFirst();
        return part.storageRef() != null && !part.storageRef().isBlank() ? part.storageRef() : null;
    }

    /** The cached result of {@code task} under {@code key}, or empty (a miss). */
    public Optional<String> find(GroupConversation gc, TaskItem task, SummaryCacheKey key) {
        IAttachmentStore attachments = attachments();
        String root = rootRefOf(task);
        if (attachments == null || root == null || key == null) {
            return Optional.empty();
        }
        try {
            Optional<IAttachmentStore.Attachment> hit = attachments.findDerived(root, Derivation.Kind.SUMMARY, key.unitId(), gc.getId());
            if (hit.isEmpty()) {
                return Optional.empty();
            }
            String text = new String(attachments.load(hit.get().storageRef(), gc.getId()), StandardCharsets.UTF_8);
            // An entry written by a development build before 6.8.0 has no first line; the
            // store found it under this key, so it is the same result.
            String header = header(key);
            text = text.startsWith(header) ? text.substring(header.length()) : text;
            return text.isBlank() ? Optional.empty() : Optional.of(text);
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("Chapter summary lookup of group conversation '%s' failed (%s); treated as a miss", LogSanitizer.sanitize(gc.getId()),
                    e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * The first line of a stored result, naming its key. The stores keep identical
     * bytes on one root once, under the unit written first, so without it a result
     * that equals an earlier one would never be found under its own key.
     */
    private static String header(SummaryCacheKey key) {
        return key.unitId() + "\n";
    }

    /**
     * Stores {@code result} under {@code key}; a failure is logged, never thrown.
     */
    public void store(GroupConversation gc, TaskItem task, SummaryCacheKey key, String result) {
        IAttachmentStore attachments = attachments();
        String root = rootRefOf(task);
        if (attachments == null || root == null || key == null || result == null || result.isBlank()) {
            return;
        }
        try {
            attachments.storeDerived((header(key) + result).getBytes(StandardCharsets.UTF_8), MIME, FILE_NAME,
                    Derivation.of(root, Derivation.Kind.SUMMARY, key.unitId()), gc.getId());
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.infof("Chapter summary of group conversation '%s' was not cached: %s", LogSanitizer.sanitize(gc.getId()),
                    e.getClass().getSimpleName());
        }
    }

    private IAttachmentStore attachments() {
        try {
            return store != null ? store.get() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
