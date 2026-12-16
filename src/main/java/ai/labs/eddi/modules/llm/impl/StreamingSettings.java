/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.bootstrap.LlmModule;
import org.eclipse.microprofile.config.ConfigProvider;

import java.util.Locale;
import java.util.Set;

/**
 * The deployment defaults of the streaming contract, read once from the
 * configuration. A task's {@code streaming} block overrides each of them (see
 * {@link ai.labs.eddi.modules.llm.model.StreamingConfig}).
 * <p>
 * Read through {@link ConfigProvider} rather than injected because the
 * streaming executors are plain objects built by {@code LlmTask}; the same
 * idiom {@code PageBounds} uses. Without a configuration source (plain unit
 * tests) the built-in defaults apply.
 *
 * @param requireFinishReason
 *            {@code eddi.llm.streaming.require-finish-reason}; {@code null}
 *            when unset — each provider's own default then applies
 * @param idleTimeoutSeconds
 *            {@code eddi.llm.streaming.idle-timeout-seconds}; {@code 0} = off;
 *            {@link #UNSET_IDLE_TIMEOUT} when unset — each provider's own
 *            default then applies ({@link #idleTimeoutSecondsFor})
 */
record StreamingSettings(Boolean requireFinishReason, long idleTimeoutSeconds) {

    static final String REQUIRE_FINISH_REASON_PROPERTY = "eddi.llm.streaming.require-finish-reason";
    static final String IDLE_TIMEOUT_PROPERTY = "eddi.llm.streaming.idle-timeout-seconds";

    /**
     * Unset: the provider decides (see
     * {@code StreamPolicy.STRICT_FINISH_REASON_TYPES}).
     */
    static final Boolean DEFAULT_REQUIRE_FINISH_REASON = null;
    static final long DEFAULT_IDLE_TIMEOUT_SECONDS = 30L;

    /**
     * The idle default for providers that send nothing while the model writes a
     * tool call's arguments ({@link #SILENT_TOOL_CALL_TYPES}): a long argument
     * otherwise read as a stream gone silent and was given up after 30 seconds.
     */
    static final long SILENT_PROVIDER_IDLE_TIMEOUT_SECONDS = 300L;

    /**
     * Providers whose stream carries no event while a tool call's arguments are
     * being written: Gemini (also on Vertex), Mistral, Ollama and Jlama deliver a
     * tool call whole, at its end.
     */
    static final Set<String> SILENT_TOOL_CALL_TYPES = Set.of(LlmModule.LLM_TYPE_GEMINI, LlmModule.LLM_TYPE_GEMINI_VERTEX,
            LlmModule.LLM_TYPE_MISTRAL, LlmModule.LLM_TYPE_OLLAMA, LlmModule.LLM_TYPE_JLAMA);

    /** {@code idleTimeoutSeconds} when the deployment sets none. */
    static final long UNSET_IDLE_TIMEOUT = -1L;

    /** The built-in defaults, without reading the configuration. */
    static final StreamingSettings DEFAULTS = new StreamingSettings(DEFAULT_REQUIRE_FINISH_REASON, UNSET_IDLE_TIMEOUT);

    /**
     * The idle limit of a stream from {@code providerType}: the deployment's
     * setting when it has one, else {@value #SILENT_PROVIDER_IDLE_TIMEOUT_SECONDS}
     * seconds for {@link #SILENT_TOOL_CALL_TYPES} and
     * {@value #DEFAULT_IDLE_TIMEOUT_SECONDS} for every other provider (and when the
     * provider is not known).
     */
    long idleTimeoutSecondsFor(String providerType) {
        if (idleTimeoutSeconds >= 0) {
            return idleTimeoutSeconds;
        }
        String type = providerType != null ? providerType.trim().toLowerCase(Locale.ROOT) : null;
        return type != null && SILENT_TOOL_CALL_TYPES.contains(type) ? SILENT_PROVIDER_IDLE_TIMEOUT_SECONDS : DEFAULT_IDLE_TIMEOUT_SECONDS;
    }

    private static volatile StreamingSettings current;

    /** The deployment's settings, read on first use. */
    static StreamingSettings global() {
        StreamingSettings value = current;
        if (value == null) {
            value = read();
            current = value;
        }
        return value;
    }

    /** Pins the settings, or with {@code null} reads them again. For tests. */
    static void override(StreamingSettings settings) {
        current = settings;
    }

    private static StreamingSettings read() {
        try {
            var config = ConfigProvider.getConfig();
            Boolean requireFinishReason = config.getOptionalValue(REQUIRE_FINISH_REASON_PROPERTY, Boolean.class)
                    .orElse(DEFAULT_REQUIRE_FINISH_REASON);
            long idle = config.getOptionalValue(IDLE_TIMEOUT_PROPERTY, Long.class).map(value -> Math.max(0L, value))
                    .orElse(UNSET_IDLE_TIMEOUT);
            return new StreamingSettings(requireFinishReason, idle);
        } catch (RuntimeException | NoClassDefFoundError e) {
            // No config source on this classpath (plain unit tests): the defaults.
            return DEFAULTS;
        }
    }
}
