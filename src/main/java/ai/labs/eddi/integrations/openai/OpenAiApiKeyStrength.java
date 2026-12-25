/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.openai;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Judges the shared key of the OpenAI-compatible API ({@code /v1}).
 * <p>
 * In key mode that one value is all that stands between the network and every
 * agent, and with {@code eddi.openai-compat.trust-user-headers=true} its holder
 * also names the user a request runs as. A key copied from the documentation,
 * or one short enough to guess, therefore protects nothing.
 * <p>
 * This class only says why a key is weak. {@link OpenAiStartupGuard} decides
 * what follows, the same way the vault treats a weak master key
 * ({@code VaultMasterKeyStrength}): a refused start in production when the
 * deployment has authorization on, unless
 * {@code eddi.openai-compat.allow-weak-api-key=true}, and a warning everywhere
 * else.
 */
public final class OpenAiApiKeyStrength {

    /** Minimum accepted length, the same floor as the vault master key. */
    public static final int MIN_LENGTH = 16;

    /** Fewer distinct characters than this is low-entropy whatever the length. */
    static final int MIN_DISTINCT_CHARS = 6;

    /**
     * Values that are published in this repository or are the placeholders people
     * reach for. Compared case-insensitively on the trimmed key. The first is the
     * key of {@code docker-compose.openwebui.yml}, the second the example in the
     * documentation.
     */
    static final Set<String> KNOWN_EXAMPLE_KEYS = Set.of("sk-eddi-demo", "sk-eddi-change-me", "changeme", "change-me", "changemenow", "password",
            "secret", "shared secret", "<shared secret>", "test", "testing", "your-api-key", "your-api-key-here", "sk-your-api-key");

    private OpenAiApiKeyStrength() {
        // Utility class
    }

    /**
     * Why {@code apiKey} is too weak to be the only credential of {@code /v1}, or
     * empty when it is acceptable. A missing key is not judged here: the guard
     * handles "no key at all" on its own.
     */
    public static Optional<String> weakness(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return Optional.empty();
        }
        String key = apiKey.strip();
        if (KNOWN_EXAMPLE_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
            return Optional.of("eddi.openai-compat.api-key is a published example value (the demo stack and the documentation use it), "
                    + "so anyone can present it");
        }
        if (key.length() < MIN_LENGTH) {
            return Optional.of("eddi.openai-compat.api-key is only " + key.length() + " characters; at least " + MIN_LENGTH + " are required");
        }
        long distinct = key.chars().distinct().count();
        if (distinct < MIN_DISTINCT_CHARS) {
            return Optional.of("eddi.openai-compat.api-key uses only " + distinct + " distinct character(s), which is too easy to guess "
                    + "whatever its length");
        }
        return Optional.empty();
    }
}
