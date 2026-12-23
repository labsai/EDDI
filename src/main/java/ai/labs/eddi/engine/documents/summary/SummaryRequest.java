/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.summary;

import ai.labs.eddi.engine.attachments.DerivedBlobs;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;

/**
 * What one summary job is asked to do (WP 4b.2): the summary model, the split
 * the units are cut under, the limits, the requester's focus and the units.
 * <p>
 * <b>Why it is a file.</b> A job carries only a short {@code configHash} (128
 * characters), and a free-text focus does not fit in a hash that a job could
 * read back. The request is therefore stored as a derived file of the document
 * — kind {@code SUMMARY}, unit {@code sumreq:<hash>} — and the job's hash names
 * it. The file is immutable and keyed by its content, so the same request
 * always names the same file and the same job; it belongs to the document and
 * is deleted with it. Derived files are not listed to a model.
 * <p>
 * The {@link #instruction} is text a model wrote: it is never a template and
 * never part of a prompt's frame — it travels as data in a fixed slot
 * ({@link SummaryPrompts}).
 *
 * @param version
 *            the format; {@value #VERSION}
 * @param llm
 *            the LLM configuration reference ({@code large.summary.llm})
 * @param agentId
 *            the agent whose task asked; its grants decide which secrets the
 *            summary model may use
 * @param strategy
 *            the split's strategy
 * @param pagesPerUnit
 *            the split's pages per unit
 * @param maxUnitTokens
 *            the split's largest unit
 * @param minUnitTokens
 *            the split's smallest unit
 * @param maxUnits
 *            the split's most units
 * @param leafOutputTokens
 *            the most tokens one call is asked to write
 * @param reduceFanIn
 *            the most inputs one reduce call takes
 * @param maxLevels
 *            the most reduce levels
 * @param maxParallelUnits
 *            leaf calls made at once
 * @param maxCostPerDocument
 *            the per-document ceiling in dollars
 * @param instruction
 *            the requester's focus; {@code null} for none
 * @param units
 *            unit ids to summarize, sorted; empty for the whole document
 * @since 6.8.0
 */
public record SummaryRequest(int version, String llm, String agentId, String strategy, int pagesPerUnit, int maxUnitTokens, int minUnitTokens,
        int maxUnits, int leafOutputTokens, int reduceFanIn, int maxLevels, int maxParallelUnits, double maxCostPerDocument, String instruction,
        List<String> units) {

    /** The format of a stored request. */
    public static final int VERSION = 1;

    /** The unit prefix of a stored request. */
    public static final String UNIT_PREFIX = "sumreq:";

    /** The file name of a stored request. */
    static final String FILE_NAME = "summary-request.json";

    static final String MIME = "application/json";

    /** The longest focus a request keeps. */
    public static final int MAX_INSTRUCTION_CHARS = 1_000;

    /** The most units a request names. */
    public static final int MAX_UNITS = 60;

    /** Sorted properties and map keys: the same request is the same bytes. */
    private static final ObjectMapper JSON = JsonMapper.builder().enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false).build();

    public SummaryRequest {
        instruction = instruction == null || instruction.isBlank() ? null : instruction.strip();
        units = units == null
                ? List.of()
                : new ArrayList<>(new LinkedHashSet<>(units)).stream().filter(u -> u != null && !u.isBlank()).sorted()
                        .toList();
    }

    /** This request with another model reference. */
    public SummaryRequest withLlm(String reference) {
        return new SummaryRequest(version, reference, agentId, strategy, pagesPerUnit, maxUnitTokens, minUnitTokens, maxUnits, leafOutputTokens,
                reduceFanIn, maxLevels, maxParallelUnits, maxCostPerDocument, instruction, units);
    }

    /** This request with a focus and units. */
    public SummaryRequest withFocus(String focus, List<String> unitIds) {
        return new SummaryRequest(version, llm, agentId, strategy, pagesPerUnit, maxUnitTokens, minUnitTokens, maxUnits, leafOutputTokens,
                reduceFanIn, maxLevels, maxParallelUnits, maxCostPerDocument, focus, unitIds);
    }

    /** The split the units are cut under. */
    public SplitConfig split() {
        SplitStrategy parsed;
        try {
            parsed = strategy == null ? SplitStrategy.AUTO : SplitStrategy.valueOf(strategy);
        } catch (IllegalArgumentException e) {
            parsed = SplitStrategy.AUTO;
        }
        return new SplitConfig(parsed, pagesPerUnit, maxUnitTokens, minUnitTokens, maxUnits);
    }

    /** The stored form. */
    public byte[] encode() {
        try {
            return JSON.writeValueAsBytes(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A summary request could not be written", e);
        }
    }

    /** A stored request, or empty when it is not one this version reads. */
    public static Optional<SummaryRequest> decode(byte[] stored) {
        if (stored == null) {
            return Optional.empty();
        }
        try {
            SummaryRequest request = JSON.readValue(stored, SummaryRequest.class);
            return request.version() == VERSION ? Optional.of(request) : Optional.empty();
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * 16 lower-case hex characters of the SHA-256 of {@link #encode()}: the same on
     * every node for the same request.
     */
    public String hash() {
        return DerivedBlobs.sha256Hex(encode()).substring(0, 16);
    }

    /** The unit of the stored request: {@code sumreq:<hash>}. */
    public String unitId() {
        return UNIT_PREFIX + hash();
    }

    /**
     * Stores the request on {@code rootRef} unless it is there already, as
     * {@code conversationId}.
     */
    public void store(IAttachmentStore store, String rootRef, String conversationId) throws AttachmentStoreException {
        if (store.findDerived(rootRef, Derivation.Kind.SUMMARY, unitId(), conversationId).isPresent()) {
            return;
        }
        store.storeDerived(encode(), MIME, FILE_NAME, Derivation.of(rootRef, Derivation.Kind.SUMMARY, unitId()), conversationId);
    }

    /** The request stored on {@code rootRef} under {@code hash}, if any. */
    public static Optional<SummaryRequest> find(IAttachmentStore store, String rootRef, String hash, String conversationId)
            throws AttachmentStoreException {
        if (hash == null || hash.isBlank()) {
            return Optional.empty();
        }
        Optional<IAttachmentStore.Attachment> stored = store.findDerived(rootRef, Derivation.Kind.SUMMARY, UNIT_PREFIX + hash, conversationId);
        if (stored.isEmpty()) {
            return Optional.empty();
        }
        Optional<SummaryRequest> request = decode(store.load(stored.get().storageRef(), conversationId));
        // A file whose content does not hash to its name is not this request.
        return request.filter(found -> found.hash().equals(hash));
    }
}
