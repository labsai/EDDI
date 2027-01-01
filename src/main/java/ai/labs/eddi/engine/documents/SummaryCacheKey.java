/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.attachments.DerivedBlobs;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * The key a summary of part of a document is cached under (WP 3.3, plan P15):
 * the {@code unitId} of a {@code SUMMARY} derived blob on the document's root,
 * found with {@code IAttachmentStore.findDerived(root, SUMMARY, key)}.
 *
 * <pre>
 * sum:&lt;splitHash&gt;:&lt;pages&gt;:&lt;instrHash&gt;:&lt;producer&gt;:&lt;model&gt;
 * </pre>
 *
 * <ul>
 * <li>{@code splitHash} — the split the pages were cut under
 * ({@code SplitConfig.hash()});</li>
 * <li>{@code pages} — the authoritative page range, {@code 12-19};</li>
 * <li>{@code instrHash} — the first 16 hex characters of the SHA-256 of the
 * rendered instruction;</li>
 * <li>{@code producer} — {@code member:<agentId>@<agentVersion>} for a group
 * member's turn, {@code service:<llmConfigId>} for the summary service (WP
 * 4b.2). The two prefixes never share an entry: a persona agent's summary and a
 * neutral one are different texts;</li>
 * <li>{@code model} — the provider and model of the producing call,
 * {@code <type>/<model>}.</li>
 * </ul>
 * Every free-form component (the agent id, the configuration id, the model, the
 * pages) has {@code %} and {@code :} percent-encoded, so the colons of the key
 * are its separators only and two different inputs never give one key (a model
 * name such as {@code llama3:8b} carries a colon).
 * <p>
 * <b>The owner is not in the key, and need not be:</b> a derived blob belongs
 * to its root, and the lookup is on the root (invariant I4). Two users who
 * uploaded the same bytes have two roots, and share nothing; on a team-owned
 * root the cache is shared by the team by construction — the same producer,
 * instruction and pages give the same answer.
 *
 * @since 6.7.0
 */
public record SummaryCacheKey(String splitHash, String pages, String instructionHash, String producer, String model) {

    /** The prefix of every summary cache key. */
    public static final String PREFIX = "sum";

    /** The producer prefix of a group member's turn. */
    public static final String MEMBER = "member";

    /** The producer prefix of the summary service. */
    public static final String SERVICE = "service";

    /** Hex characters of the instruction hash. */
    static final int INSTRUCTION_HASH_CHARS = 16;

    public SummaryCacheKey {
        Objects.requireNonNull(splitHash, "splitHash");
        Objects.requireNonNull(pages, "pages");
        Objects.requireNonNull(instructionHash, "instructionHash");
        Objects.requireNonNull(producer, "producer");
        Objects.requireNonNull(model, "model");
    }

    /**
     * The key of a group member's summary.
     *
     * @param renderedInstruction
     *            the instruction exactly as the member was given it
     * @param model
     *            {@code <type>/<model>} of the member's model
     */
    public static SummaryCacheKey forMember(String splitHash, String pages, String renderedInstruction, String agentId, int agentVersion,
                                            String model) {
        return new SummaryCacheKey(splitHash, pages, instructionHash(renderedInstruction),
                MEMBER + ":" + encode(Objects.requireNonNull(agentId, "agentId")) + "@" + agentVersion, model);
    }

    /** The key of a summary the summary service made with an LLM configuration. */
    public static SummaryCacheKey forService(String splitHash, String pages, String renderedInstruction, String llmConfigId,
                                             String model) {
        return new SummaryCacheKey(splitHash, pages, instructionHash(renderedInstruction),
                SERVICE + ":" + encode(Objects.requireNonNull(llmConfigId, "llmConfigId")), model);
    }

    /**
     * The first {@value #INSTRUCTION_HASH_CHARS} hex characters of the SHA-256 of
     * {@code instruction} (UTF-8).
     */
    public static String instructionHash(String instruction) {
        String hex = DerivedBlobs.sha256Hex(Objects.requireNonNull(instruction, "instruction").getBytes(StandardCharsets.UTF_8));
        return hex.substring(0, INSTRUCTION_HASH_CHARS);
    }

    /** The key as stored: the {@code unitId} of the {@code SUMMARY} blob. */
    public String unitId() {
        return String.join(":", PREFIX, encode(splitHash), encode(pages), instructionHash, producer, encode(model));
    }

    @Override
    public String toString() {
        return unitId();
    }

    /** {@code %} and {@code :} percent-encoded; nothing else changes. */
    static String encode(String component) {
        StringBuilder out = new StringBuilder(component.length());
        for (int i = 0; i < component.length(); i++) {
            char c = component.charAt(i);
            switch (c) {
                case '%' -> out.append("%25");
                case ':' -> out.append("%3A");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
