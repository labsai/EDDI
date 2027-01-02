/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.crypto;

import ai.labs.eddi.secrets.model.SecretMetadata;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Keyed tags that tie a secret's two grant lists to the row they were written
 * for.
 * <p>
 * {@code allowedAgents} says who may use a secret and {@code allowedHosts}
 * where it may be sent, and for both an absent or empty list means "no limit".
 * The ciphertext is bound to its row, but the lists are plain columns that a
 * grant edit rewrites without touching the value. Each list therefore carries a
 * tag of its own: {@code HMAC-SHA256} under a key only a node holding the
 * master key can derive, over the tenant, the key name, which list it is, and
 * the list's meaning. A list that changes without its tag no longer verifies.
 *
 * <h3>Why one tag per list</h3> A grant edit and a host edit are independent
 * single-column writes. One tag over both lists would have to be computed from
 * a read of the other column, so two legitimate edits running at the same time
 * would leave a tag that matches neither result. With a tag per list, each
 * write stores its list and its tag in one statement and nothing else is
 * involved.
 *
 * <h3>What is and is not in the tag</h3> The list's <em>meaning</em>, not its
 * spelling: every way of writing "all agents" ({@code null}, empty, a list with
 * {@code "*"}) gives one tag, entries are sorted and de-duplicated, and
 * {@code null} and empty hosts are the same. So a store that returns
 * {@code null} where another returns {@code []} verifies alike. Neither the
 * ciphertext nor the DEK generation is included, so a value rotation, a DEK
 * rotation and a KEK rotation leave every tag valid.
 *
 * <h3>What it does not do</h3> A tag proves the list was written by this
 * deployment for this row. It does not prove the list is the newest one: an
 * older list put back together with its own older tag still verifies.
 */
public final class VaultGrantBinding {

    private static final String HMAC_ALGORITHM = "HmacSHA256";

    /** Version marker of a tag. */
    public static final String PREFIX = "g1:";

    /** The label the tag key is derived under. */
    public static final String KEY_LABEL = "eddi-vault-grant-binding|v1";

    /** What a {@link #sendAsDataTag} covers; no {@link Field} has this label. */
    private static final String SEND_AS_DATA_LABEL = "send-as-data";

    /** Which of the two lists a tag covers. */
    public enum Field {
        AGENTS("agents"), HOSTS("hosts");

        private final String label;

        Field(String label) {
            this.label = label;
        }
    }

    /** How a stored tag relates to the list stored next to it. */
    public enum State {
        /** The tag is the tag of the list. */
        VALID,
        /** The row has no tag for the list: written before tags existed. */
        MISSING,
        /** The row has a tag and it is not the tag of the list. */
        MISMATCH,
        /** The list holds an entry that is not text, so no tag can cover it. */
        MALFORMED
    }

    private VaultGrantBinding() {
        // Utility class
    }

    /**
     * Whether a stored list means something a tag can cover: every entry is text.
     * Old data may hold an entry that is not (a store reads it as {@code null}). An
     * agent list that grants every agent means that whatever else it holds.
     */
    public static boolean wellFormed(Field field, List<String> list) {
        return list == null || field == Field.AGENTS && SecretMetadata.grantsAllAgents(list) || list.stream().noneMatch(Objects::isNull);
    }

    /** The tag of {@code allowedAgents} on the row {@code tenantId/keyName}. */
    public static String agentsTag(byte[] key, String tenantId, String keyName, List<String> allowedAgents) {
        return tag(key, Field.AGENTS, tenantId, keyName, SecretMetadata.canonicalGrant(allowedAgents));
    }

    /** The tag of {@code allowedHosts} on the row {@code tenantId/keyName}. */
    public static String hostsTag(byte[] key, String tenantId, String keyName, List<String> allowedHosts) {
        return tag(key, Field.HOSTS, tenantId, keyName, allowedHosts == null ? List.of() : allowedHosts);
    }

    private static String tag(byte[] key, Field field, String tenantId, String keyName, List<String> list) {
        if (!wellFormed(field, list)) {
            throw new IllegalArgumentException("A grant list with an entry that is not text cannot be tagged");
        }
        return tagOf(key, encode(field.label, tenantId, keyName, list));
    }

    private static String tagOf(byte[] key, byte[] data) {
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(key, data));
    }

    /**
     * The stored form of "the secret of the row {@code tenantId/keyName} may be
     * sent as data" ({@link SecretMetadata#sendAsData}). The tag <em>is</em> the
     * permission: nothing else is stored, and a row without it does not have the
     * permission. So a database change alone cannot grant it, and there is no value
     * next to a tag that could disagree with it.
     */
    public static String sendAsDataTag(byte[] key, String tenantId, String keyName) {
        return tagOf(key, encode(SEND_AS_DATA_LABEL, tenantId, keyName, List.of("true")));
    }

    /** Whether {@code storedTag} is {@link #sendAsDataTag} of that row. */
    public static boolean permitsSendAsData(byte[] key, String tenantId, String keyName, String storedTag) {
        return storedTag != null && MessageDigest.isEqual(sendAsDataTag(key, tenantId, keyName).getBytes(StandardCharsets.UTF_8),
                storedTag.getBytes(StandardCharsets.UTF_8));
    }

    /** How {@code storedTag} relates to {@code list}. Constant-time on the tag. */
    public static State check(byte[] key, Field field, String tenantId, String keyName, List<String> list, String storedTag) {
        if (!wellFormed(field, list)) {
            return State.MALFORMED;
        }
        if (storedTag == null || storedTag.isEmpty()) {
            return State.MISSING;
        }
        String expected = field == Field.AGENTS ? agentsTag(key, tenantId, keyName, list) : hostsTag(key, tenantId, keyName, list);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), storedTag.getBytes(StandardCharsets.UTF_8))
                ? State.VALID
                : State.MISMATCH;
    }

    /**
     * Every part is length-prefixed with its UTF-8 byte length, so no choice of
     * tenant, key name or entry can make two different rows or lists encode alike.
     */
    private static byte[] encode(String label, String tenantId, String keyName, List<String> list) {
        StringBuilder data = new StringBuilder("eddi-vault-grant|v1|").append(label).append('|');
        part(data, tenantId == null ? "" : tenantId);
        part(data, keyName == null ? "" : keyName);
        TreeSet<String> entries = new TreeSet<>();
        entries.addAll(list);
        data.append(entries.size()).append('|');
        for (String entry : entries) {
            part(data, entry);
        }
        return data.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void part(StringBuilder data, String value) {
        data.append(value.getBytes(StandardCharsets.UTF_8).length).append(':').append(value).append('|');
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(key, HMAC_ALGORITHM));
            return mac.doFinal(data);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 computation failed", e);
        }
    }
}
