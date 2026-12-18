/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration.postgres;

import ai.labs.eddi.integration.AuditCheckpointTestProfile;
import ai.labs.eddi.integration.PostgresIntegrationTestProfile;

import java.util.HashMap;
import java.util.Map;

/** The PostgreSQL integration profile with audit checkpoints switched on. */
public class PostgresAuditCheckpointTestProfile extends PostgresIntegrationTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
        overrides.putAll(AuditCheckpointTestProfile.checkpointOverrides());
        return overrides;
    }
}
