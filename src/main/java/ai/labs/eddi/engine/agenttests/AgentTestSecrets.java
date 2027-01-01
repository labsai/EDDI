/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantChecker;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The values a test case's {@code secretContext} stands for. A stored suite
 * never holds a credential: each value is either a vault reference — resolved
 * here, in memory, for the agent under test, when a conversation is started or
 * resumed — or a fixture marker, a value that is a test token by construction
 * ({@code fixture-…} / {@code fixture_…}) and is sent as it is.
 * <p>
 * A reference that is not granted to the agent, does not exist, or cannot be
 * read (the vault is off) fails the case. It is never sent as its literal text,
 * and no resolved value is returned anywhere but to the caller: messages name
 * the key and the reference, never a value.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class AgentTestSecrets {

    /**
     * A fixture marker: unmistakably a test value, never a real credential.
     */
    public static final Pattern FIXTURE = Pattern.compile("fixture[-_][A-Za-z0-9._-]{1,200}");

    /** A value that is exactly one vault reference. */
    private static final Pattern WHOLE_REFERENCE = Pattern.compile(SecretReference.VAULT_PATTERN);

    /** Longest {@code secretContext} value accepted. */
    public static final int MAX_VALUE_LENGTH = 512;

    /**
     * Why a secret with a host list is not a test secret: the agent receives the
     * plain value and its templates may render it into any request, so the list
     * could not be enforced after that.
     */
    private static final String RESTRICTED_HOSTS = " is restricted to particular hosts (allowedHosts) and cannot be used as a test "
            + "secret, because the agent under test receives its plain value. Use a test credential without a host restriction (it can be "
            + "granted to this agent only), or write the ${vault:...} reference in the API call's header, where the host is checked";

    private final SecretResolver secretResolver;
    private final VaultGrantChecker grantChecker;

    @Inject
    public AgentTestSecrets(SecretResolver secretResolver, VaultGrantChecker grantChecker) {
        this.secretResolver = secretResolver;
        this.grantChecker = grantChecker;
    }

    /** A {@code secretContext} value could not be made available to the test. */
    public static final class UnavailableSecretException extends Exception {
        public UnavailableSecretException(String message) {
            super(message);
        }
    }

    /** Whether a stored {@code secretContext} value is a fixture marker. */
    public static boolean isFixture(String value) {
        return value != null && value.length() <= MAX_VALUE_LENGTH && FIXTURE.matcher(value).matches();
    }

    /**
     * Whether a stored {@code secretContext} value is exactly one vault reference.
     */
    public static boolean isVaultReference(String value) {
        return value != null && value.length() <= MAX_VALUE_LENGTH && WHOLE_REFERENCE.matcher(value).matches();
    }

    /**
     * The values to send for {@code agentId}: fixtures as they are, references
     * resolved. Hold the result in memory only, for the conversation at hand.
     *
     * @throws UnavailableSecretException
     *             naming the first key that cannot be used, and why — never a value
     */
    public Map<String, String> resolve(Map<String, String> secretContext, String agentId) throws UnavailableSecretException {
        var resolved = new LinkedHashMap<String, String>();
        if (secretContext == null) {
            return resolved;
        }
        for (var entry : secretContext.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (isFixture(value)) {
                resolved.put(key, value);
            } else if (isVaultReference(value)) {
                resolved.put(key, resolveReference(key, value, agentId));
            } else {
                // A suite saved before this rule, or written around the validator.
                throw new UnavailableSecretException("secretContext." + key
                        + " is neither a ${vault:...} reference nor a fixture marker (fixture-...); it is not sent");
            }
        }
        return resolved;
    }

    /**
     * The first reference of {@code secretContext} that names a secret restricted
     * to particular hosts, as the message for whoever starts the run — or
     * {@code null}. Reads metadata only, and says nothing about a secret whose
     * metadata cannot be read: {@link #resolve} decides that when the value is
     * needed.
     */
    public String restrictedReference(Map<String, String> secretContext) {
        if (secretContext == null) {
            return null;
        }
        for (var entry : secretContext.entrySet()) {
            if (!isVaultReference(entry.getValue())) {
                continue;
            }
            try {
                SecretMetadata metadata = grantChecker.metadataOf(SecretReference.parse(entry.getValue()));
                if (metadata != null && SecretMetadata.restrictsHosts(metadata.allowedHosts())) {
                    return "secretContext." + entry.getKey() + " (" + entry.getValue() + ")" + RESTRICTED_HOSTS;
                }
            } catch (IllegalArgumentException e) {
                // Not a reference that names a secret; resolve() reports it per case.
            }
        }
        return null;
    }

    /**
     * {@link #restrictedReference} over every case of {@code suite}, naming the
     * case; null when no case names such a secret.
     */
    public String restrictedReferenceIn(AgentTestSuite suite) {
        if (suite == null || suite.cases() == null) {
            return null;
        }
        for (AgentTestSuite.TestCase testCase : suite.cases()) {
            String refused = testCase != null ? restrictedReference(testCase.secretContext()) : null;
            if (refused != null) {
                return "Case '" + testCase.name() + "': " + refused + ".";
            }
        }
        return null;
    }

    /**
     * The one call into {@link SecretResolver}, kept on its own so a change of its
     * signature is a one-line change here.
     */
    private String resolveVaultValue(String reference, String agentId) {
        // For the agent under test: the resolver enforces the secret's grant for that
        // agent, bound to the same vault state as the value it reads.
        return secretResolver.resolveValue(reference, SecretAccess.agent(agentId));
    }

    private String resolveReference(String key, String reference, String agentId) throws UnavailableSecretException {
        String where = "secretContext." + key + " (" + reference + ")";
        SecretReference secret;
        try {
            secret = SecretReference.parse(reference);
        } catch (IllegalArgumentException e) {
            throw new UnavailableSecretException(where + " is not a valid vault reference");
        }
        SecretMetadata metadata = grantChecker.metadataOf(secret);
        if (metadata == null) {
            throw new UnavailableSecretException(where + " cannot be used: the vault is not available, or the secret does not exist");
        }
        if (!SecretMetadata.grantsAllAgents(metadata.allowedAgents()) && !metadata.allowedAgents().contains(agentId)) {
            throw new UnavailableSecretException(where + " is not granted to the agent under test (" + agentId + ")");
        }
        if (SecretMetadata.restrictsHosts(metadata.allowedHosts())) {
            throw new UnavailableSecretException(where + RESTRICTED_HOSTS);
        }
        String value;
        try {
            value = resolveVaultValue(reference, agentId);
        } catch (SecretResolver.SecretChangingException e) {
            throw new UnavailableSecretException(where + " could not be resolved: the secret was being changed; try again");
        } catch (SecretResolver.SecretNotGrantedException e) {
            throw new UnavailableSecretException(where + " is not granted to the agent under test (" + agentId + ")");
        }
        if (value == null || value.equals(reference) || SecretReference.isVaultReference(value)) {
            throw new UnavailableSecretException(where + " could not be resolved");
        }
        return value;
    }
}
