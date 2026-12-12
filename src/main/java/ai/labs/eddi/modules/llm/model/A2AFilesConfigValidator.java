/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.model;

import ai.labs.eddi.configs.LenientConfigWrite;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AFilesConfig;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Save-time validation of an A2A peer's {@code files} block. A violation is an
 * {@link IllegalArgumentException}, which the store layer answers with a 400
 * like the other LLM configuration checks.
 * <p>
 * {@code maxBytesPerCall} may only lower the operator's
 * {@code eddi.a2a.files.outbound.max-bytes-per-call}: a higher value is refused
 * here with the bound named. A stored value that is above it later (an import,
 * or a bound tightened since) is clamped at use with a warning, never refused.
 */
public final class A2AFilesConfigValidator {

    private static final Logger LOGGER = Logger.getLogger(A2AFilesConfigValidator.class);

    /** The operator bound on bytes per call. */
    public static final String MAX_BYTES_PROPERTY = "eddi.a2a.files.outbound.max-bytes-per-call";

    /** The built-in value of {@link #MAX_BYTES_PROPERTY}. */
    public static final long DEFAULT_MAX_BYTES = 10_485_760L;

    static final int MAX_MIME_TYPES = 50;
    static final int MAX_MIME_TYPE_LENGTH = 127;

    /** {@code type/subtype}, no wildcard, no parameters. */
    private static final Pattern MIME_TYPE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*");

    private A2AFilesConfigValidator() {
    }

    /**
     * Validates the {@code files} block of every peer.
     *
     * @param peers
     *            the task's {@code a2aAgents}; {@code null} is valid
     * @param fieldPath
     *            where they sit, e.g. {@code langchain.task[0].a2aAgents}
     */
    public static void validate(List<A2AAgentConfig> peers, String fieldPath) {
        if (peers == null || peers.isEmpty()) {
            return;
        }
        for (int i = 0; i < peers.size(); i++) {
            A2AAgentConfig peer = peers.get(i);
            if (peer != null && peer.getFiles() != null) {
                validate(peer.getFiles(), fieldPath + "[" + i + "].files", operatorBound());
            }
        }
    }

    /** The contract, with the operator bound supplied. */
    static void validate(A2AFilesConfig files, String fieldPath, long bound) {
        if (files == null) {
            return;
        }
        Long max = files.getMaxBytesPerCall();
        if (max != null) {
            if (max < 1) {
                throw new IllegalArgumentException(fieldPath + ".maxBytesPerCall must be a positive number of bytes");
            }
            if (max > bound) {
                if (LenientConfigWrite.isActive()) {
                    // An import, sync or copy of an existing configuration: accept as written;
                    // the value is clamped at use.
                    LOGGER.warnf("%s.maxBytesPerCall is %d, above the deployment's bound of %d bytes (%s); it is clamped at use", fieldPath, max,
                            bound, MAX_BYTES_PROPERTY);
                    validateMimeTypes(files, fieldPath);
                    return;
                }
                throw new IllegalArgumentException(fieldPath + ".maxBytesPerCall is " + max + ", above the deployment's bound of " + bound
                        + " bytes (" + MAX_BYTES_PROPERTY + ")");
            }
        }
        validateMimeTypes(files, fieldPath);
    }

    private static void validateMimeTypes(A2AFilesConfig files, String fieldPath) {
        List<String> mimeTypes = files.getMimeTypes();
        if (mimeTypes != null) {
            if (mimeTypes.size() > MAX_MIME_TYPES) {
                throw new IllegalArgumentException(fieldPath + ".mimeTypes lists more than " + MAX_MIME_TYPES + " media types");
            }
            for (String type : mimeTypes) {
                if (type == null || type.isBlank() || type.strip().length() > MAX_MIME_TYPE_LENGTH
                        || !MIME_TYPE.matcher(type.strip()).matches()) {
                    throw new IllegalArgumentException(fieldPath + ".mimeTypes must list exact media types such as \"application/pdf\" "
                            + "(no wildcards, no parameters)");
                }
            }
        }
    }

    /**
     * {@value #MAX_BYTES_PROPERTY}, read statically (stores have no injected
     * config); the built-in value when unset, unreadable or not positive.
     */
    static long operatorBound() {
        try {
            Config config = ConfigProvider.getConfig();
            Optional<Long> value = config.getOptionalValue(MAX_BYTES_PROPERTY, Long.class);
            return value.filter(v -> v > 0).orElse(DEFAULT_MAX_BYTES);
        } catch (RuntimeException e) {
            return DEFAULT_MAX_BYTES;
        }
    }
}
