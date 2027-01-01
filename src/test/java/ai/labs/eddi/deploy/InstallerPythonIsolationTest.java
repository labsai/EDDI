/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.deploy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * install.sh falls back to python3 where jq is missing. Without {@code -I},
 * Python imports modules from the folder the installer happens to run in.
 */
class InstallerPythonIsolationTest {

    @Test
    @DisplayName("install.sh starts python3 in isolated mode only")
    void pythonRunsIsolated() throws IOException {
        List<String> calls = InstallerScripts.read(InstallerScripts.INSTALL_SH).lines()
                .filter(line -> line.matches(".*python3 +(-\\w+ +)*-c\\b.*")).toList();
        assertTrue(calls.size() >= 10, "the pattern no longer finds the python3 calls: " + calls);
        assertEquals(List.of(), calls.stream().filter(line -> !line.contains("python3 -I -c")).toList());
    }
}
