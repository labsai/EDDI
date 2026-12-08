/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.httpclient.bootstrap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@code httpcalls}' DNS-rebinding defence ({@code HttpClientModule}) reasons
 * that the address a request connects to was resolved through the JDK, the same
 * resolver {@code ApiCallExecutor} validated the URL with: Quarkus keeps
 * Vert.x's own async DNS resolver off unless
 * {@code quarkus.vertx.use-async-dns} is true. Since Quarkus 4 that key is
 * fixed at build time, so the shipped configuration is the whole story; this
 * fails if it ever turns the resolver on.
 */
class AsyncDnsStaysOffTest {

    @Test
    @DisplayName("the shipped configuration never turns on Vert.x's async DNS resolver")
    void asyncDnsIsOff() throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(Path.of("src", "main", "resources", "application.properties"), StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        for (String key : properties.stringPropertyNames()) {
            if (key.endsWith("quarkus.vertx.use-async-dns")) {
                assertFalse(Boolean.parseBoolean(properties.getProperty(key).trim()), key + " must stay false");
            }
        }
    }
}
