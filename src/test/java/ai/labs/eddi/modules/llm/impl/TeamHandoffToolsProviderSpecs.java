/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import java.util.List;

/**
 * The parameters {@code handoff_to_team} declared before WP-7.4, in order — the
 * spec with files off must still declare exactly these.
 */
final class TeamHandoffToolsProviderSpecs {

    static final List<String> ARGUMENTS_WITHOUT_FILES = List.of("team", "subject", "description", "priority", "reference", "hypothesis",
            "metric", "target", "reviewDate");

    private TeamHandoffToolsProviderSpecs() {
    }
}
