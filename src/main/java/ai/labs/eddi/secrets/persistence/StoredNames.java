/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.persistence;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Reads a stored grant list without failing on old or foreign data: one
 * unreadable row must not end the listing of all of them. What is not text is
 * read as {@code null}, which the grant check refuses
 * ({@link ai.labs.eddi.secrets.crypto.VaultGrantBinding#wellFormed}).
 */
final class StoredNames {

    private StoredNames() {
        // Utility class
    }

    /** {@code stored} as names; null when absent, one null for "not a list". */
    static List<String> of(Object stored) {
        if (stored == null) {
            return null;
        }
        List<String> names = new ArrayList<>();
        for (Object entry : stored instanceof List<?> list ? list : Collections.singletonList(null)) {
            names.add(entry instanceof String name ? name : null);
        }
        return names;
    }
}
