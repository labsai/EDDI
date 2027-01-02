/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import java.util.HashMap;
import java.util.Map;

/**
 * {@link HeaderIdentityTestProfile} with team libraries on, and a limit that
 * makes a PDF above 100 KB one that only a background job reads.
 */
public class DocumentLibraryTestProfile extends HeaderIdentityTestProfile {

    static final Map<String, String> LIBRARY_OVERRIDES = Map.of(
            "eddi.workspaces.enabled", "true",
            "eddi.documents.team-library.enabled", "true",
            "eddi.documents.team-library.on-contributor-erasure", "keep",
            "eddi.attachments.max-size-bytes", "100000",
            "eddi.attachments.large.max-size-bytes", "20000000");

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
        overrides.putAll(LIBRARY_OVERRIDES);
        return overrides;
    }
}
