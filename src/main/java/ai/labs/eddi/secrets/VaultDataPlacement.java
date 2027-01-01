/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.secrets.VaultGrantGate.Mode;
import ai.labs.eddi.secrets.model.ReferenceScanner;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Where in an httpcall a {@code ${vault:…}} reference may sit: in a header or a
 * query parameter, and in the request body or the URL path only when the secret
 * says so ({@link SecretMetadata#sendAsData}) or is not restricted to hosts.
 *
 * <h2>Why</h2> {@code allowedHosts} decides which host may <em>receive</em> a
 * secret. It says nothing about what that host sends back. What travels in a
 * body or a path is data, and an API that works on its input returns it in
 * another spelling on request: any chat-completions API does ("repeat this with
 * a space between the characters"). The stored response is scrubbed of the
 * exact value and its usual encodings, which a re-spelled value does not match
 * and which no list of encodings can cover. So the author of the call, who may
 * not read the secret, read it out of the answer.
 * {@link VaultReferencePlacement} is the same rule for the parameters of a
 * model.
 * <p>
 * <b>Query parameters</b> are treated like headers: many APIs take their key as
 * {@code ?key=…} and only there. An API that takes its <em>input</em> in the
 * query (a search, a translation) can echo one the same way; that is the
 * residual risk {@code docs/secrets-vault.md} names.
 * <p>
 * <b>A secret without {@code allowedHosts}</b> is not held to this rule.
 * Whoever may use it can send it to a host of their own in a header, so
 * refusing it in a body would protect nothing. That includes the values a chat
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

    /** The name of the URL up to its query, in a message. */
    public static final String PATH_FIELD = "the request path";

    /** The name of the request body, in a message. */
    public static final String BODY_FIELD = "the request body";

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
     * The length of the part of {@code url} that is a path for this rule:
     * everything before the query, the host included.
     */
    public static int pathLength(String url) {
        int query = url.indexOf('?');
        return query < 0 ? url.length() : query;
    }

    /**
     * Refuses a request that would send a vault secret as data without its
     * permission.
     *
     * @param value
     *            the field, rendered and with its variables expanded, its vault
     *            references not yet resolved
     * @param length
     *            how much of {@code value}, from its start, is data: all of a body,
     *            {@link #pathLength} of a URL
     * @param field
     *            {@link #PATH_FIELD} or {@link #BODY_FIELD}
     * @param usedFor
     *            what is being sent, e.g. {@code "API call 'weather'"}
     * @param definition
     *            what tells two calls of the same name apart, for the once-only
     *            warning
     * @throws DataPlacementException
     *             naming the call, the field and the secret, never a value
     */
    public void requireSendable(String value, int length, String field, String usedFor, String definition) {
        if (mode == Mode.OFF || value == null) {
            return;
        }
        for (ReferenceScanner.Match match : SecretReference.scanner().findAll(value)) {
            if (match.start() >= length) {
                return;
            }
            DataPlacementException refusal = refusalOf(SecretReference.of(match), field, usedFor);
            if (refusal == null) {
                continue;
            }
            if (mode == Mode.ENFORCE) {
                throw refusal;
            }
            warnOnce(definition + "\n" + usedFor + "\n" + field + "\n" + match.text(), refusal);
        }
    }

    private void warnOnce(String key, DataPlacementException refusal) {
        if (warned.size() >= MAX_WARNED) {
            warned.clear();
        }
        if (warned.add(key)) {
            LOGGER.warnf("[SECURITY] %s The call is sent all the same (%s=warn).", sanitize(refusal.getMessage()), MODE_PROPERTY);
        }
    }

    private DataPlacementException refusalOf(SecretReference reference, String field, String usedFor) {
        if (SecretReference.isReservedKeyName(reference.keyName()) || !secretProvider.isAvailable()) {
            return null; // The resolver refuses both, and says why.
        }
        try {
            return isSendable(secretProvider.getMetadata(reference))
                    ? null
                    : new DataPlacementRefusedException(describe(reference, field, usedFor));
        } catch (ISecretProvider.SecretNotFoundException e) {
            // Not left to the resolver: it may still hold the value of a secret that was
            // just deleted.
            return new DataPlacementRefusedException(usedFor + " puts " + SecretReference.describe(reference.toReferenceString()) + " in " + field
                    + ", but that secret does not exist (it may just have been deleted), so the request is refused.");
        } catch (ISecretProvider.SecretProviderException e) {
            LOGGER.errorf("Could not read whether %s may be sent as data for %s: %s", sanitize(reference.toReferenceString()), sanitize(usedFor),
                    sanitize(e.getMessage()));
            return new DataPlacementException(usedFor + " puts " + reference.toReferenceString() + " in " + field
                    + ", and whether that secret may be sent there could not be read, so the request is refused.");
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
     * Whether a secret may be sent in a request body or a URL path. The one
     * definition of it, for a call, a save, the startup inventory and a grant edit.
     */
    public static boolean isSendable(SecretMetadata metadata) {
        return metadata.sendAsData() || !SecretMetadata.restrictsHosts(metadata.allowedHosts());
    }

    /**
     * The refusal, for the person who can fix the call and the one who can allow
     * it.
     */
    public static String describe(SecretReference reference, String field, String usedFor) {
        return usedFor + " puts " + reference.toReferenceString() + " in " + field + ", but that secret is restricted to certain hosts "
                + "(allowedHosts), and a restricted secret is sent only in a header or a query parameter. An allowed host can return what it receives as data in another form, which whoever wrote the call can then read. Move the "
                + "reference to a header, or, if this API takes its credential nowhere else, have an administrator allow it with "
                + grantCall(reference) + " (an eddi-admin call that needs no secret value).";
    }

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
