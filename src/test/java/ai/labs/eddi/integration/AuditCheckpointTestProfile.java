/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import java.util.HashMap;
import java.util.Map;

/**
 * The MongoDB integration profile with audit checkpoints switched on: the
 * shortest interval the setting allows, and no settle delay, so an entry is
 * coverable the moment it is stored.
 */
public class AuditCheckpointTestProfile extends IntegrationTestProfile {

    /** The checkpoint settings both database variants of the test run with. */
    public static Map<String, String> checkpointOverrides() {
        return Map.of("eddi.audit.checkpoints.enabled", "true", "eddi.audit.checkpoints.interval", "PT1M",
                "eddi.audit.checkpoints.settle-delay", "PT0S", "eddi.schedule.poll-interval", "5s", "eddi.audit.checkpoints.publish.log.enabled",
                "true",
                "quarkus.log.category.\"eddi.audit.checkpoint.publication\".level", "INFO");
    }

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
        overrides.putAll(checkpointOverrides());
        return overrides;
    }
}
