/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import java.util.HashMap;
import java.util.Map;

/**
 * {@link DocumentLibraryTestProfile} on the {@code postgres} datastore.
 */
public class PostgresDocumentLibraryTestProfile extends PostgresIntegrationTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
        overrides.put("authorization.enabled", "true");
        overrides.put("eddi.test.header-identity", "true");
        overrides.putAll(DocumentLibraryTestProfile.LIBRARY_OVERRIDES);
        return overrides;
    }
}
