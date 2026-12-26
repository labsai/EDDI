/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.persistence;

/**
 * A vault metadata entry exists but holds no text. Never reported as an absent
 * entry: "never written" is what a new deployment looks like, and callers
 * decide by it.
 */
public class DamagedMetadataException extends PersistenceException {

    public DamagedMetadataException(String key) {
        super("The vault metadata entry '" + key + "' exists but its value is not text");
    }
}
