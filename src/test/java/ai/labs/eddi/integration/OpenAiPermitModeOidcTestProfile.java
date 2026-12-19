/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link OpenAiCompatTestProfile} with authentication switched ON: OIDC against
 * {@link FakeOidcProviderResource}, authorization enforced, no unauthenticated
 * opt-out. The adapter runs in its default {@code permit} mode, so
 * {@code OpenAiPermitModeAuthMechanism} is active.
 */
public class OpenAiPermitModeOidcTestProfile extends OpenAiCompatTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
        overrides.put("quarkus.oidc.tenant-enabled", "true");
        overrides.put("authorization.enabled", "true");
        overrides.put("eddi.security.allow-unauthenticated", "false");
        // The fake provider has no userinfo endpoint worth calling.
        overrides.put("quarkus.oidc.authentication.user-info-required", "false");
        return overrides;
    }

    @Override
    public List<TestResourceEntry> testResources() {
        return List.of(new TestResourceEntry(FakeOidcProviderResource.class));
    }
}
