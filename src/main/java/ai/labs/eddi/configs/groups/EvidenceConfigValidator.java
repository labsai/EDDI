/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.EvidenceConfig;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Save-time (and import-time) validation of {@code evidenceConfig}. Shape only:
 * whether a named group exists is not checked, so a ZIP naming a team this
 * instance does not have still imports; a read then finds no consent and is
 * refused.
 */
public final class EvidenceConfigValidator {

    /** Exact ids only: what a group id looks like on either database. */
    private static final Pattern GROUP_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private EvidenceConfigValidator() {
    }

    /** Validates a group's {@code evidenceConfig}; {@code null} is valid. */
    public static void validate(AgentGroupConfiguration config) {
        if (config == null || config.getEvidenceConfig() == null) {
            return;
        }
        EvidenceConfig evidence = config.getEvidenceConfig();
        validateIds(evidence.sharedWith(), "evidenceConfig.sharedWith");
        validateIds(evidence.readFrom(), "evidenceConfig.readFrom");
    }

    private static void validateIds(List<String> ids, String path) {
        if (ids.size() > EvidenceConfig.MAX_GROUPS) {
            throw new IllegalArgumentException(path + " has " + ids.size() + " entries; at most " + EvidenceConfig.MAX_GROUPS + " are allowed");
        }
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            if (id == null || !GROUP_ID.matcher(id).matches()) {
                throw new IllegalArgumentException(path + "[" + i + "] must be an exact group id (letters, digits, '-'), got '" + id
                        + "'; wildcards are not supported");
            }
            if (!seen.add(id)) {
                throw new IllegalArgumentException(path + "[" + i + "] '" + id + "' is listed twice");
            }
        }
    }
}
