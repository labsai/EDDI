/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.secrets.CredentialPlacement.DataUse;
import ai.labs.eddi.secrets.VaultGrantGate.Mode;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Where in an httpcall, and in the custom headers and query parameters of a
 * model, a {@code ${vault:…}} reference to a secret that is restricted to hosts
 * may stand: where it is the request's credential ({@link CredentialPlacement}:
 * a header or a query parameter that is nothing but the credential). Anywhere
 * else it is sent as data, which the secret must allow
 * ({@link SecretMetadata#sendAsData}).
 *
 * <h2>Why</h2> {@code allowedHosts} decides which host may <em>receive</em> a
 * secret. It says nothing about what that host does with it. What an API takes
 * as input it returns in another spelling (any chat-completions API does:
 * "repeat this with a space between the characters"), stores, or forwards: a
 * messaging token sent as the {@code text} of a message arrives in the author's
 * own channel. The stored response is scrubbed of the exact value and its usual
 * encodings, which covers none of that. So the author of the call, who may not
 * read the secret, read it. {@link VaultReferencePlacement} says which
 * parameters of a model take a credential at all.
 * <p>
 * <b>What is left</b> is a host that returns a credential-named query parameter
 * or a credential-shaped header as content. {@code docs/secrets-vault.md} names
 * it.
 * <p>
 * <b>A secret without {@code allowedHosts}</b> is not held to this rule.
 * Whoever may use it can send it to a host of their own in a header, so
 * refusing it elsewhere would protect nothing. That includes the values a chat
 * user typed ({@link AutoVaultedSecrets}), which a login call posts. The rule
 * starts to apply when an administrator gives the secret a host list.
 * <p>
 * The check runs on the value as it is about to be resolved, after the
 * {@code ${vars:…}} references in it were expanded, and before the vault is
 * asked for the secret. {@value #MODE_PROPERTY} decides what a violation costs:
 * {@code enforce} (the default) refuses the call, {@code warn} sends it and
 * logs once per call definition, {@code off} does not check.
 */
@ApplicationScoped
public class VaultDataPlacement {

    private static final Logger LOGGER = Logger.getLogger(VaultDataPlacement.class);

    public static final String MODE_PROPERTY = "eddi.vault.data-placement";

    /**
     * The value the bundled {@code application.properties} ships, kept equal to it:
     * a configuration that leaves the key out must not get a weaker mode.
     */
    public static final String DEFAULT_MODE_NAME = "enforce";

    /** Call definitions remembered as warned about, before starting over. */
    private static final int MAX_WARNED = 10_000;

    private final ISecretProvider secretProvider;
    private final Mode mode;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    @Inject
    public VaultDataPlacement(ISecretProvider secretProvider,
            @ConfigProperty(name = MODE_PROPERTY, defaultValue = DEFAULT_MODE_NAME) String mode) {
        this.secretProvider = secretProvider;
        this.mode = parseMode(mode);
    }

    /**
     * Blank is the default; an unrecognised value is rejected, never defaulted, so
     * that a typo cannot leave the rule off while it appears to be on.
     */
    static Mode parseMode(String value) {
        if (value == null || value.isBlank()) {
            return Mode.ENFORCE;
        }
        for (Mode mode : Mode.values()) {
            if (mode.name().equalsIgnoreCase(value.strip())) {
                return mode;
            }
        }
        throw new IllegalArgumentException("Unknown " + MODE_PROPERTY + " value '" + value + "'. Valid values: off, warn, enforce");
    }

    /** The configured mode. */
    public Mode mode() {
        return mode;
    }

    /**
     * Refuses a request that would send a vault secret as data without its
     * permission.
     *
     * @param uses
     *            what {@link CredentialPlacement} found in one field of the request
     * @param usedFor
     *            what is being sent, e.g. {@code "API call 'weather'"}
     * @param definition
     *            what tells two calls of the same name apart, for the once-only
     *            warning
     * @throws DataPlacementException
     *             naming the call, the field and the secret, never a value
     */
    public void requirePermission(List<DataUse> uses, String usedFor, String definition) {
        if (mode == Mode.OFF) {
            return;
        }
        for (DataUse use : uses) {
            DataPlacementException refusal = refusalOf(use, usedFor);
            if (refusal == null) {
                continue;
            }
            if (mode == Mode.ENFORCE) {
                throw refusal;
            }
            warnOnce(definition + "\n" + usedFor + "\n" + use, refusal);
        }
    }

    /**
     * {@link #requirePermission} for one reference, as a check on the metadata of
     * the record its value is read from
     * ({@link SecretResolver#resolveWithBinding}).
     */
    public Consumer<SecretMetadata> permissionCheck(DataUse use, String usedFor, String definition) {
        return metadata -> {
            if (mode == Mode.OFF || isSendable(metadata)) {
                return;
            }
            var refusal = new DataPlacementRefusedException(describe(use, usedFor));
            if (mode == Mode.ENFORCE) {
                throw refusal;
            }
            warnOnce(definition + "\n" + usedFor + "\n" + use, refusal);
        };
    }

    private void warnOnce(String key, DataPlacementException refusal) {
        if (warned.size() >= MAX_WARNED) {
            warned.clear();
        }
        if (warned.add(key)) {
            LOGGER.warnf("[SECURITY] %s The call is sent all the same (%s=warn).", sanitize(refusal.getMessage()), MODE_PROPERTY);
        }
    }

    private DataPlacementException refusalOf(DataUse use, String usedFor) {
        SecretReference reference = use.secret();
        if (SecretReference.isReservedKeyName(reference.keyName()) || !secretProvider.isAvailable()) {
            return null; // The resolver refuses both, and says why.
        }
        String puts = usedFor + " puts " + reference.toReferenceString() + " in " + use.field();
        try {
            return isSendable(secretProvider.getMetadata(reference)) ? null : new DataPlacementRefusedException(describe(use, usedFor));
        } catch (ISecretProvider.SecretNotFoundException e) {
            // Not left to the resolver: it may still hold the value of a secret that was
            // just deleted.
            return new DataPlacementRefusedException(
                    puts + ", but that secret does not exist in tenant '" + reference.tenantId()
                            + "' (it may just have been deleted), so the request "
                            + "is refused.");
        } catch (ISecretProvider.GrantIntegrityException e) {
            // Written for an administrator: names the call that confirms the grant.
            return new DataPlacementException(puts + ", and the secret is not handed out: " + e.getMessage());
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.errorf("Could not read whether %s may be sent as data for %s: %s", sanitize(reference.toReferenceString()), sanitize(usedFor),
                    sanitize(e.getMessage()));
            return new DataPlacementException(puts + ", and whether that secret may be sent there could not be read, so the request is refused.");
        }
    }

    /**
     * Whether {@code reference} is known not to be sendable as data. A secret that
     * does not exist yet, or whose metadata cannot be read, is not known to be: for
     * a check that sends nothing (a save, the startup inventory).
     */
    public boolean isKnownUnsendable(SecretReference reference) {
        if (SecretReference.isReservedKeyName(reference.keyName()) || !secretProvider.isAvailable()) {
            return false;
        }
        try {
            return !isSendable(secretProvider.getMetadata(reference));
        } catch (ISecretProvider.SecretNotFoundException | ISecretProvider.SecretProviderException e) {
            return false;
        }
    }

    /**
     * Whether a secret may be sent as data. The one definition of it, for a call, a
     * save, the startup inventory and a grant edit.
     */
    public static boolean isSendable(SecretMetadata metadata) {
        return metadata.sendAsData() || !SecretMetadata.restrictsHosts(metadata.allowedHosts());
    }

    /**
     * The refusal, for the person who can fix the call and the one who can allow
     * it.
     */
    public static String describe(DataUse use, String usedFor) {
        return usedFor + " puts " + use.secret().toReferenceString() + " in " + use.field() + ", where it is sent as data. That secret is "
                + "restricted to certain hosts (allowedHosts), and " + ALLOWED_PLACES + " Elsewhere an allowed host can return, store or forward "
                + "it, and whoever wrote the call can then read it. Move the reference there, or, if this API takes its credential nowhere "
                + "else (a vendor header with an unusual name, for one), have an administrator allow it with " + grantCall(use.secret())
                + " (an eddi-admin call that needs no secret value).";
    }

    /** Where a restricted secret needs no permission, for messages. */
    public static final String ALLOWED_PLACES = "a restricted secret is sent only as the whole value of a credential header such as "
            + "Authorization, X-Api-Key or X-Auth-Token (alone or after one scheme word, as in 'Bearer ${vault:…}') or of a query parameter with "
            + "a credential name such as api_key.";

    /** The REST call that gives a secret the permission. */
    public static String grantCall(SecretReference reference) {
        return "PUT /secretstore/secrets/" + reference.tenantId() + "/" + reference.keyName()
                + "/grant {\"allowedAgents\": [the secret's current list], \"sendAsData\": true}";
    }

    /**
     * A secret was about to be sent as data and may not be, or whether it may could
     * not be read.
     */
    public static class DataPlacementException extends IllegalStateException {
        public DataPlacementException(String message) {
            super(message);
        }
    }

    /**
     * The configuration itself is refused, which is never the server's fault: a
     * conversation start that fails on it answers 422 and not 500.
     */
    public static class DataPlacementRefusedException extends DataPlacementException implements AgentConfigurationRefusal {
        public DataPlacementRefusedException(String message) {
            super(message);
        }
    }
}
