/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.persistence.DamagedMetadataException;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.function.Supplier;

/**
 * One point in time, kept in the vault's metadata and authenticated with a key
 * only a node holding the master key can derive.
 * <p>
 * Two migrations use one each to remember "since when": the binding of grant
 * lists and the retirement of unbound sealed data. The record lives in the same
 * database as the data it describes, so it is signed: a value written or
 * altered by anybody without the key reads as {@link Read#unreadable}, never as
 * a point in time of their choosing. What a signature cannot show is that the
 * record was <em>removed</em>; each user of this class says what an absent
 * record means for it.
 */
final class VaultStateMarker {

    /** What the store holds under the marker's key. */
    record Read(String raw, Instant since, boolean unreadable) {

        boolean absent() {
            return raw == null;
        }

        boolean present() {
            return since != null;
        }
    }

    private static final String VERSION = "v1";

    private final ISecretPersistence persistence;
    private final Supplier<byte[]> key;
    private final String metaKey;

    VaultStateMarker(ISecretPersistence persistence, Supplier<byte[]> key, String metaKey) {
        this.persistence = persistence;
        this.key = key;
        this.metaKey = metaKey;
    }

    Read read() {
        String raw;
        try {
            raw = persistence.getMetaValue(metaKey);
        } catch (DamagedMetadataException e) {
            return new Read("", null, true); // There is a record, and not one of ours.
        }
        if (raw == null) {
            return new Read(null, null, false);
        }
        String[] parts = raw.split("\\|", 3);
        if (parts.length == 3 && VERSION.equals(parts[0])) {
            try {
                long millis = Long.parseLong(parts[1]);
                if (MessageDigest.isEqual(signature(millis).getBytes(StandardCharsets.UTF_8), parts[2].getBytes(StandardCharsets.UTF_8))) {
                    return new Read(raw, Instant.ofEpochMilli(millis), false);
                }
            } catch (NumberFormatException e) {
                // Falls through: not a value this class wrote.
            }
        }
        return new Read(raw, null, true);
    }

    /**
     * Stores {@code since} unless a record already exists, and returns what the
     * store holds afterwards — the record of whichever node wrote first.
     *
     * @return the stored record; absent when the store keeps no metadata
     */
    Read writeIfAbsent(Instant since) {
        String winner = persistence.setMetaValueIfAbsent(metaKey, encode(since));
        return winner == null ? new Read(null, null, false) : read();
    }

    /** Replaces whatever is stored with {@code since}. */
    Read overwrite(Instant since) {
        persistence.setMetaValue(metaKey, encode(since));
        return read();
    }

    /** Removes the record as it stands; one written meanwhile is left alone. */
    void remove() {
        try {
            String raw = persistence.getMetaValue(metaKey);
            if (raw != null) {
                persistence.deleteMetaValueIfEquals(metaKey, raw);
            }
        } catch (DamagedMetadataException e) {
            persistence.deleteMetaValue(metaKey);
        }
    }

    private String encode(Instant since) {
        long millis = since.toEpochMilli();
        return VERSION + "|" + millis + "|" + signature(millis);
    }

    private String signature(long millis) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.get(), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(("eddi-vault-state|" + VERSION + "|" + metaKey + "|" + millis).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
