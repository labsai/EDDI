/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Writes and removes a library document's <b>memory card</b> (WP-5a.3): one
 * user-memory entry per document, so that the user's agents know at the start
 * of a conversation which documents the user keeps.
 * <ul>
 * <li><b>Key</b> {@code doc:<card id>}, the card id being the first 16 hex
 * characters of SHA-256({@code ownerKey|storageRef}). Never the storage
 * reference: keys are shown to models in memory listings and as property names,
 * and a reference is a capability.</li>
 * <li><b>Category</b> {@value UserMemoryWriteRules#DOCUMENT_CATEGORY}, accepted
 * from this class only ({@link UserMemoryWriteRules#validateServerWrite}); the
 * memory tool, REST and MCP refuse it and every {@code doc:} key.</li>
 * <li><b>Value</b> metadata only, at most {@value #MAX_VALUE_CHARS} characters
 * as JSON: {@code name} (the qualified name), {@code title}, {@code pages},
 * {@code savedAt}. The title is the one the document was saved under — the
 * {@code title} given to {@code saveToLibrary} or the file name — never text
 * from inside the PDF (its {@code /Title} or outline): a card is persistent,
 * cross-conversation model input, and document text in it would make an
 * injection durable. No summary, no document text.</li>
 * <li><b>Visibility</b> follows the library scope: {@code self} (owned by the
 * agent the document was saved for) or {@code global}. User memory's
 * {@code group} visibility is not mirrored.</li>
 * <li><b>Origin</b>: a card written from a mail-started conversation carries
 * its taint ({@link UserMemoryEntry#origin}), like any memory that conversation
 * writes, and a rewrite never clears it: its title may have been chosen by
 * whoever sent the mail, so no untainted conversation recalls it.</li>
 * </ul>
 * Card writes never fail the library operation that causes them: a failure is
 * logged and the document stands. Removal goes by key, so a card that is
 * already gone (erasure deletes the user's memories before the library's
 * documents) is no error.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentCardWriter {

    private static final Logger LOGGER = Logger.getLogger(DocumentCardWriter.class);

    /** Longest card value, as JSON. */
    public static final int MAX_VALUE_CHARS = 1_000;

    private static final int LIBRARY_PAGE = 100;

    /** Hex characters of the card id. */
    static final int CARD_ID_HEX_CHARS = 16;

    /** The fields a card value holds — and the only ones recall passes on. */
    public static final List<String> VALUE_FIELDS = List.of("name", "title", "pages", "savedAt");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Instance<IUserMemoryStore> storeInstance;
    private final IUserMemoryStore directStore;

    @Inject
    public DocumentCardWriter(Instance<IUserMemoryStore> userMemoryStore) {
        this.storeInstance = userMemoryStore;
        this.directStore = null;
    }

    /**
     * Direct construction, for tests.
     *
     * @param userMemoryStore
     *            the store, or {@code null}: nothing is written
     */
    public DocumentCardWriter(IUserMemoryStore userMemoryStore) {
        this.storeInstance = null;
        this.directStore = userMemoryStore;
    }

    private IUserMemoryStore store() {
        if (storeInstance != null) {
            return storeInstance.isResolvable() ? storeInstance.get() : null;
        }
        return directStore;
    }

    // ------------------------------------------------------------------ the card

    /**
     * The card key of a document: {@code doc:} and the first 16 hex characters of
     * SHA-256({@code ownerKey|storageRef}).
     */
    public static String cardKey(String ownerKey, String storageRef) {
        if (ownerKey == null || storageRef == null) {
            throw new IllegalArgumentException("A card key needs the owner key and the storage reference");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((ownerKey + "|" + storageRef).getBytes(StandardCharsets.UTF_8));
            return UserMemoryWriteRules.DOCUMENT_CARD_KEY_PREFIX + HexFormat.of().formatHex(digest).substring(0, CARD_ID_HEX_CHARS);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * The card value of a document: metadata from the library entry only, at most
     * {@value #MAX_VALUE_CHARS} characters as JSON (the title is shortened until it
     * fits). {@code null} when even an empty title does not fit.
     */
    public static Map<String, Object> cardValue(LibraryEntry entry) {
        String title = entry.title() != null ? entry.title() : "";
        Map<String, Object> whole = valueWithTitle(entry, title);
        if (jsonLength(whole) <= MAX_VALUE_CHARS) {
            return whole;
        }
        if (jsonLength(valueWithTitle(entry, "")) > MAX_VALUE_CHARS) {
            return null;
        }
        // The longest prefix of the title that fits (JSON escapes make the length of
        // a prefix not simply its character count).
        int fits = 0;
        int tooLong = title.length();
        while (tooLong - fits > 1) {
            int mid = (fits + tooLong) >>> 1;
            if (jsonLength(valueWithTitle(entry, prefix(title, mid))) <= MAX_VALUE_CHARS) {
                fits = mid;
            } else {
                tooLong = mid;
            }
        }
        return valueWithTitle(entry, prefix(title, fits).strip());
    }

    private static String prefix(String title, int end) {
        int cut = end;
        if (cut > 0 && Character.isHighSurrogate(title.charAt(cut - 1))) {
            cut--;
        }
        return title.substring(0, cut);
    }

    private static Map<String, Object> valueWithTitle(LibraryEntry entry, String title) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("name", DocumentLibraryService.nameOf(entry).format());
        value.put("title", title);
        if (entry.pageCount() != null) {
            value.put("pages", entry.pageCount());
        }
        if (entry.savedAt() != null) {
            value.put("savedAt", entry.savedAt().toString());
        }
        return value;
    }

    /** The card of a library document, as user memory stores it. */
    public static UserMemoryEntry card(String userId, LibraryEntry entry) {
        return card(userId, entry, null);
    }

    /**
     * The card, recording {@code writerAgentId} (the agent whose save or open
     * produced it, {@code null} for a user or administrator action) as its last
     * writer, so a reader that requires peer verification is not shown a card
     * another agent wrote - a global card included, whose {@code sourceAgentId}
     * stays null.
     */
    public static UserMemoryEntry card(String userId, LibraryEntry entry, String writerAgentId) {
        Map<String, Object> value = cardValue(entry);
        if (value == null) {
            return null;
        }
        // self: owned by the agent the document was saved for, which alone reads it;
        // global: no owning agent, every agent of the user reads it.
        Visibility visibility = entry.agentScope() != null ? Visibility.self : Visibility.global;
        Instant now = Instant.now();
        return new UserMemoryEntry(null, userId, cardKey(entry.ownerKey(), entry.storageRef()), value, UserMemoryWriteRules.DOCUMENT_CATEGORY,
                visibility, entry.agentScope(), List.of(), null, false, 0, now, now, null, null, List.of(), writerAgentId, null);
    }

    private static int jsonLength(Map<String, Object> value) {
        try {
            return MAPPER.writeValueAsString(value).length();
        } catch (JsonProcessingException e) {
            return Integer.MAX_VALUE;
        }
    }

    // ------------------------------------------------------------------ write /
    // remove

    /**
     * {@link #write(String, LibraryEntry, String)} from an untainted conversation
     * (a card that is tainted already stays tainted).
     */
    public boolean write(String userId, LibraryEntry entry) {
        return write(userId, entry, null, null);
    }

    /**
     * Writes (or rewrites) the card of a document of {@code userId}'s library.
     * Rewriting moves the card to the front of the recall order, which is by last
     * write: the library rewrites it whenever the document is opened.
     *
     * @param origin
     *            the origin taint of the conversation that saves or opens the
     *            document ({@code TurnOrigin#ofConversation}), {@code null} when no
     *            mail started it. Combined with the taint the card already carries,
     *            so an untainted open never clears it.
     * @return whether a card was written
     */
    public boolean write(String userId, LibraryEntry entry, String origin) {
        return write(userId, entry, origin, null);
    }

    /**
     * {@link #write(String, LibraryEntry, String)} recording {@code writerAgentId}
     * as the card's last writer.
     */
    public boolean write(String userId, LibraryEntry entry, String origin, String writerAgentId) {
        IUserMemoryStore store = store();
        if (store == null || userId == null || userId.isBlank() || entry == null || entry.storageRef() == null || entry.ownerKey() == null) {
            return false;
        }
        try {
            UserMemoryEntry card = card(userId, entry, writerAgentId);
            String violation = card == null
                    ? "the card does not fit " + MAX_VALUE_CHARS + " characters"
                    : UserMemoryWriteRules.validateServerWrite(card);
            if (violation != null) {
                LOGGER.warnf("Not writing the memory card of a library document: %s", violation);
                return false;
            }
            store.upsert(card.withOrigin(TurnOrigin.combine(TurnOrigin.normalise(origin), storedTaint(store, userId, card.key()))));
            return true;
        } catch (Exception e) {
            LOGGER.warnf("Could not write the memory card of a library document of user '%s': %s", sanitize(userId),
                    e.getClass().getSimpleName());
            return false;
        }
    }

    /** The taint a stored card under {@code key} carries, or {@code null}. */
    private static String storedTaint(IUserMemoryStore store, String userId, String key) throws Exception {
        String taint = null;
        for (UserMemoryEntry stored : store.getEntriesByCategory(userId, UserMemoryWriteRules.DOCUMENT_CATEGORY)) {
            if (key.equals(stored.key()) && stored.isTainted()) {
                taint = TurnOrigin.combine(taint, stored.origin());
            }
        }
        return taint;
    }

    /**
     * Removes the card of the document {@code storageRef} of {@code ownerKey}'s
     * library from {@code userId}'s memories. A card that is not there is no error.
     *
     * @return how many entries were removed
     */
    public int remove(String userId, String ownerKey, String storageRef) {
        IUserMemoryStore store = store();
        if (store == null || userId == null || userId.isBlank() || ownerKey == null || storageRef == null) {
            return 0;
        }
        int removed = 0;
        try {
            String key = cardKey(ownerKey, storageRef);
            for (UserMemoryEntry entry : store.getEntriesByCategory(userId, UserMemoryWriteRules.DOCUMENT_CATEGORY)) {
                if (key.equals(entry.key()) && entry.id() != null) {
                    store.deleteEntry(entry.id());
                    removed++;
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not remove the memory card of a library document of user '%s': %s", sanitize(userId),
                    e.getClass().getSimpleName());
        }
        return removed;
    }

    // ------------------------------------------------------------------ recall

    /**
     * How many cards the agent of a configured workflow component recalls: for an
     * LLM configuration, the largest effective {@code library.maxCardsRecalled} of
     * its tasks whose {@code library.enabled} and {@code library.memoryCard} are
     * both on (several tasks of one agent read the same user's cards, so the
     * largest wins); 0 for anything else, and for a block that cannot be resolved.
     */
    public static int cardsRecalled(Object component, DocumentSettings settings) {
        if (!(component instanceof LlmConfiguration configuration) || configuration.tasks() == null) {
            return 0;
        }
        int recalled = 0;
        for (LlmConfiguration.Task task : configuration.tasks()) {
            // A task without a documents block still gets the library tools when the
            // operator's defaults enable them (LibraryToolsProvider resolves it the
            // same way), so its recall counts too.
            if (task == null) {
                continue;
            }
            try {
                EffectiveDocumentsConfig.Library library = EffectiveDocumentsConfig
                        .resolve(task.getDocuments(), settings != null ? settings : DocumentSettings.none()).library();
                if (library.enabled() && library.memoryCard()) {
                    recalled = Math.max(recalled, library.maxCardsRecalled());
                }
            } catch (RuntimeException e) {
                LOGGER.debugf("The documents block of an LLM task could not be resolved for card recall: %s", e.getClass().getSimpleName());
            }
        }
        return recalled;
    }

    /**
     * {@link #recall(IUserMemoryStore, IAttachmentStore, String, String, boolean, boolean, int)}
     * for an untainted conversation: no tainted card.
     */
    public static List<Map<String, Object>> recall(IUserMemoryStore store, String userId, String agentId, boolean verifyingReader, int max)
            throws Exception {
        return recall(store, null, userId, agentId, verifyingReader, false, max);
    }

    /**
     * The cards {@code agentId} is shown at the start of a conversation, most
     * recently written (saved or opened) first, at most {@code max}: the user's
     * {@code global} cards and the {@code self} cards of this agent. A reader that
     * requires peer verification is shown no card another agent wrote, and a
     * conversation no mail started is shown no card a mail-started one wrote (the
     * same rule the stores apply to a recall of memories). Each card is reduced to
     * {@link #VALUE_FIELDS}, strings and numbers only, so whatever a store holds,
     * only card metadata reaches a template.
     * <p>
     * The card of a removed document is hidden. An untainted one does not outlast
     * the removal for long; a tainted one stays until the document is deleted
     * ({@code DocumentReconciler}), so a tainted card is recalled only when
     * {@code library} says its document is there and not removed.
     *
     * @param library
     *            the store of the library's documents, read only when a tainted
     *            card would be recalled; with {@code null}, or when it cannot be
     *            read, no tainted card is
     * @param includeTainted
     *            whether the conversation is tainted itself, and so may read
     *            tainted cards
     */
    public static List<Map<String, Object>> recall(IUserMemoryStore store, IAttachmentStore library, String userId, String agentId,
                                                   boolean verifyingReader, boolean includeTainted, int max)
            throws Exception {
        if (store == null || userId == null || max <= 0) {
            return List.of();
        }
        List<UserMemoryEntry> cards = new ArrayList<>(store.getEntriesByCategory(userId, UserMemoryWriteRules.DOCUMENT_CATEGORY));
        cards.removeIf(card -> !visibleTo(card, agentId, verifyingReader) || (!includeTainted && card.isTainted()));
        cards.sort(Comparator.comparing(UserMemoryEntry::updatedAt, Comparator.nullsLast(Comparator.<Instant>reverseOrder())));
        List<Map<String, Object>> recalled = new ArrayList<>();
        Map<String, Boolean> removed = null;
        for (UserMemoryEntry card : cards) {
            if (recalled.size() >= max) {
                break;
            }
            if (card.isTainted()) {
                removed = removed != null ? removed : removedOrNone(library, userId);
                if (!Boolean.FALSE.equals(removed.get(card.key()))) {
                    continue;
                }
            }
            Map<String, Object> value = metadataOf(card.value());
            if (value != null) {
                recalled.add(value);
            }
        }
        return recalled;
    }

    /** {@link #removedByCardKey}; empty when the library cannot be read. */
    private static Map<String, Boolean> removedOrNone(IAttachmentStore library, String userId) {
        String ownerKey = LibraryIdentity.ownerKeyOf(userId);
        if (library == null || ownerKey == null) {
            return Map.of();
        }
        try {
            return removedByCardKey(library, ownerKey);
        } catch (RuntimeException e) {
            LOGGER.warnf("Leaving out the mail-tainted memory cards of user '%s': the library could not be read (%s)", sanitize(userId),
                    e.getClass().getSimpleName());
            return Map.of();
        }
    }

    /** The card keys of a library's documents, and whether each is removed. */
    public static Map<String, Boolean> removedByCardKey(IAttachmentStore library, String ownerKey) {
        Map<String, Boolean> keys = new HashMap<>();
        String last = null;
        while (true) {
            List<LibraryEntry> page = library.pageOfLibrary(ownerKey, last, LIBRARY_PAGE);
            if (page.isEmpty()) {
                return keys;
            }
            page.forEach(entry -> keys.put(cardKey(ownerKey, entry.storageRef()), entry.removed()));
            last = page.getLast().storageRef();
        }
    }

    private static boolean visibleTo(UserMemoryEntry card, String agentId, boolean verifyingReader) {
        if (!UserMemoryWriteRules.isDocumentCardKey(card.key())) {
            return false;
        }
        boolean visible = card.visibility() == Visibility.global
                || (card.visibility() == Visibility.self && agentId != null && agentId.equals(card.sourceAgentId()));
        return visible && !(verifyingReader && card.writtenByAgentOtherThan(agentId));
    }

    private static Map<String, Object> metadataOf(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        for (String field : VALUE_FIELDS) {
            Object v = map.get(field);
            if (v instanceof String s) {
                metadata.put(field, s.length() > MAX_VALUE_CHARS ? s.substring(0, MAX_VALUE_CHARS) : s);
            } else if (v instanceof Number n) {
                metadata.put(field, n.longValue() == n.doubleValue() ? (Object) n.longValue() : n);
            }
        }
        return metadata.containsKey("name") ? metadata : null;
    }
}
