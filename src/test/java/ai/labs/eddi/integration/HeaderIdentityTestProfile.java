/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import java.util.HashMap;
import java.util.Map;

/**
 * The integration profile with authorization on and callers identified by
 * {@link TestHeaderIdentityMechanism}: for tests about what different accounts
 * and roles may see.
 */
public class HeaderIdentityTestProfile extends IntegrationTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
        overrides.put("authorization.enabled", "true");
        overrides.put("eddi.test.header-identity", "true");
        return overrides;
    }
}
