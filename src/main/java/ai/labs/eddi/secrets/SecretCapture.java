/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.secrets.model.SecretReference;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolves the vault references of a client's parameters and captures, at the
 * point of substitution, the plaintext each one was replaced with — what the
 * client built from the result holds.
 * <p>
 * Each distinct reference is resolved once, on its own, through
 * {@link SecretResolver#resolveSecrets} (the resolver's own semantics: cache,
 * reserved names, a disabled vault leaving it in place), and the values are
 * assembled here. So a by-value scrubber learns exactly the secret each
 * reference stood for: {@code prefix-${vault:key}} captures the secret, not
 * {@code prefix-secret}, and two references in one value, or a secret
 * containing a separator, are captured as the separate secrets they are.
 * Nothing is resolved a second time, so a rotation in between cannot make the
 * captured value differ from the one in the client.
 * <p>
 * A {@code customHeaders} or {@code customQueryParams} parameter whose whole
 * value is one reference to a JSON object also captures each top-level value,
 * as the builders' string maps send it: the client transmits the header or
 * query values one by one, so a provider error echoes one of them, never the
 * whole object. A value of {@link ResolvedCredentials#MIN_LENGTH} characters or
 * more goes into {@code captured}, recorded process-wide. A shorter one, from
 * {@link ResolvedCredentials#MIN_SHORT_LENGTH} characters, goes into
 * {@code heldOnly}: the caller records it against the client that holds it only
 * ({@link ResolvedCredentials#recordHeld}), so it withholds that client's
 * failures and nobody else's.
 * <p>
 * A user's own secret (a slot auto-vaulted from a {@code scope: "secret"}
 * property, reaching the parameter through a template) goes into
 * {@code heldOnly} as well, whatever its length: recorded process-wide, a text
 * of that user's choice would vanish from everybody's log and errors.
 */
public final class SecretCapture {

    /** The key of the one-entry map each reference is resolved in. */
    private static final String RESOLVED_KEY = "reference";

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * The parameters whose value the builders parse as a map and send one entry at
     * a time. Only these get their entries captured one by one: the captured values
     * are recorded process-wide ({@link ResolvedCredentials#record}), so capturing
     * every field of any vaulted JSON object (a service-account file, say) would
     * scrub its non-secret fields from every agent's errors.
     */
    private static final Set<String> MAP_PARAMETERS = Set.of("customHeaders", "customQueryParams");

    private SecretCapture() {
    }

    /**
     * @param captured
     *            receives the plaintexts to record process-wide and against the
     *            client
     * @param heldOnly
     *            receives the short members of a vaulted header or query map, and
     *            users' own secrets, to record against the client that holds them
     *            only — never process-wide, where a value such as {@code "prod"}
     *            would withhold every agent's errors
     * @param uncapturedKeys
     *            parameters whose references are resolved but not captured: an
     *            identity such as a database {@code user}, which is no secret on
     *            its own, and whose capture would withhold every error mentioning
     *            it
     * @param access
     *            who the references are resolved for: each one is resolved under
     *            its grant
     *            ({@link SecretResolver#resolveSecrets(Map, SecretAccess)})
     * @return {@code params} with every resolvable reference replaced; one that
     *         could not be resolved stays in place, for
     *         {@link SecretResolver#requireResolved} to refuse
     */
    public static Map<String, String> resolve(SecretResolver secretResolver, Map<String, String> params, Collection<String> captured,
                                              Collection<String> heldOnly, Set<String> uncapturedKeys, SecretAccess access) {
        Set<String> capturedReferences = new HashSet<>();
        Set<String> wholeValueReferences = new HashSet<>();
        List<String> capturedValues = new ArrayList<>();
        List<String> heldOnlyValues = new ArrayList<>();
        for (Map.Entry<String, String> parameter : params.entrySet()) {
            if (!uncapturedKeys.contains(parameter.getKey()) && parameter.getValue() != null) {
                Collection<String> references = VaultHostAllowlist.referencesIn(List.of(parameter.getValue()));
                capturedReferences.addAll(references);
                if (MAP_PARAMETERS.contains(parameter.getKey()) && references.size() == 1
                        && references.contains(parameter.getValue().strip())) {
                    wholeValueReferences.addAll(references);
                }
            }
        }
        Map<String, String> plaintextOf = new HashMap<>();
        for (String reference : VaultHostAllowlist.referencesIn(params.values())) {
            Map<String, String> single = secretResolver.resolveSecrets(Map.of(RESOLVED_KEY, reference), access);
            String plaintext = single == null ? null : single.get(RESOLVED_KEY);
            if (plaintext != null && !plaintext.equals(reference)) {
                plaintextOf.put(reference, plaintext);
                if (capturedReferences.contains(reference)) {
                    boolean usersOwn = AutoVaultedSecrets.isReservedName(SecretReference.parse(reference).keyName());
                    List<String> target = usersOwn ? heldOnlyValues : capturedValues;
                    target.add(plaintext);
                    if (wholeValueReferences.contains(reference)) {
                        for (String member : objectValues(plaintext)) {
                            int length = member.strip().length();
                            if (length >= ResolvedCredentials.MIN_LENGTH) {
                                target.add(member);
                            } else if (length >= ResolvedCredentials.MIN_SHORT_LENGTH) {
                                heldOnlyValues.add(member);
                            }
                        }
                    }
                }
            }
        }
        captured.addAll(capturedValues);
        heldOnly.addAll(heldOnlyValues);
        if (plaintextOf.isEmpty()) {
            return params;
        }
        var resolved = new HashMap<>(params);
        resolved.replaceAll((key, value) -> value == null || !SecretReference.isVaultReference(value)
                ? value
                : SecretReference.scanner().replaceAll(value, match -> plaintextOf.getOrDefault(match.text(), match.text())));
        return resolved;
    }

    /**
     * The top-level values of {@code plaintext} when it is a JSON object, each as
     * {@code String.valueOf} renders it; empty for anything else. The caller sorts
     * them by length.
     */
    private static List<String> objectValues(String plaintext) {
        if (!plaintext.strip().startsWith("{")) {
            return List.of();
        }
        try {
            Map<String, Object> parsed = JSON.readValue(plaintext, new TypeReference<LinkedHashMap<String, Object>>() {
            });
            List<String> values = new ArrayList<>();
            if (parsed != null) {
                for (Object value : parsed.values()) {
                    if (value != null) {
                        values.add(String.valueOf(value));
                    }
                }
            }
            return values;
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }
}
