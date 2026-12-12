/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.model;

import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AFilesConfig;
import ai.labs.eddi.configs.LenientConfigWrite;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class A2AFilesConfigValidatorTest {

    private static A2AFilesConfig files(Long maxBytes, List<String> mimeTypes) {
        A2AFilesConfig files = new A2AFilesConfig();
        files.setAllow(true);
        files.setMaxBytesPerCall(maxBytes);
        files.setMimeTypes(mimeTypes);
        return files;
    }

    @Test
    void absentIsValid() {
        assertDoesNotThrow(() -> A2AFilesConfigValidator.validate(null, "p"));
        assertDoesNotThrow(() -> A2AFilesConfigValidator.validate(List.of(new A2AAgentConfig()), "p"));
        assertDoesNotThrow(() -> A2AFilesConfigValidator.validate(files(null, null), "p", 100));
    }

    @Test
    void aValueAboveTheBoundIsRefusedWithTheBoundNamed() {
        var e = assertThrows(IllegalArgumentException.class, () -> A2AFilesConfigValidator.validate(files(101L, null), "x.files", 100));

        assertTrue(e.getMessage().contains("x.files.maxBytesPerCall"), e.getMessage());
        assertTrue(e.getMessage().contains(A2AFilesConfigValidator.MAX_BYTES_PROPERTY), e.getMessage());
        assertDoesNotThrow(() -> A2AFilesConfigValidator.validate(files(100L, null), "x.files", 100));
    }

    @Test
    void aLenientWriteAcceptsAValueAboveTheBound_butStillChecksTheRest() throws Exception {
        assertDoesNotThrow(() -> LenientConfigWrite.call(() -> {
            A2AFilesConfigValidator.validate(files(101L, null), "x.files", 100);
            return null;
        }));
        assertThrows(IllegalArgumentException.class, () -> LenientConfigWrite.call(() -> {
            A2AFilesConfigValidator.validate(files(101L, List.of("*/*")), "x.files", 100);
            return null;
        }));
    }

    @Test
    void aNonPositiveValueIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> A2AFilesConfigValidator.validate(files(0L, null), "x", 100));
    }

    @Test
    void mediaTypesMustBeExact() {
        assertDoesNotThrow(() -> A2AFilesConfigValidator.validate(files(null, List.of("application/pdf", "image/svg+xml")), "x", 100));
        for (String bad : List.of("image/*", "pdf", "text/plain; charset=utf-8", " ")) {
            assertThrows(IllegalArgumentException.class, () -> A2AFilesConfigValidator.validate(files(null, List.of(bad)), "x", 100), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> A2AFilesConfigValidator.validate(files(null, Arrays.asList((String) null)), "x", 100));
        assertThrows(IllegalArgumentException.class,
                () -> A2AFilesConfigValidator.validate(files(null, Collections.nCopies(51, "image/png")), "x", 100));
    }

    @Test
    void everyPeerIsChecked_withItsIndexInTheMessage() {
        A2AAgentConfig ok = new A2AAgentConfig();
        A2AAgentConfig bad = new A2AAgentConfig();
        bad.setFiles(files(null, List.of("*/*")));

        var e = assertThrows(IllegalArgumentException.class,
                () -> A2AFilesConfigValidator.validate(List.of(ok, bad), "langchain.task[0].a2aAgents"));
        assertTrue(e.getMessage().startsWith("langchain.task[0].a2aAgents[1].files.mimeTypes"), e.getMessage());
    }

    @Test
    void theOperatorBoundDefaultsWithoutConfig() {
        assertTrue(A2AFilesConfigValidator.operatorBound() > 0);
    }
}
