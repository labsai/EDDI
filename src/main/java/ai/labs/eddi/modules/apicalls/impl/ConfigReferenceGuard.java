/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.secrets.model.SecretReference;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Makes sure an apicall resolves only the credential references its
 * configuration wrote.
 * <p>
 * {@code ApiCallExecutor} renders a template first and resolves
 * {@code ${vault:...}}, {@code ${eddivault:...}}, {@code ${connection:...}} and
 * {@code ${caller:...}} in the rendered string afterwards. Conversation data is
 * substituted into that string verbatim — the user's message, a model reply, an
 * earlier API response, client context. So a body of {@code {"q":
 * "{memory.current.input}"}} and the input {@code ${vault:another-agents-key}}
 * rendered to a string holding that reference, and the resolver then put the
 * plaintext secret into the outgoing request. Grants did not stop it: they are
 * checked when an agent is deployed, not when a secret is read.
 * <p>
 * The rule: every credential reference in the rendered value must also appear
 * in the configuration template of that same field — or be the value of a
 * property the template names that {@code SecretPropertyVault} itself wrote,
 * which {@link Property#getAutoVaulted()} records. Anything else came from
 * data, and the call is refused rather than resolved.
 * <p>
 * {@code ${vars:...}} is not itself a credential reference: global variables
 * hold configuration such as model names and base URLs, and resolving one a
 * user typed reveals nothing an agent configuration could not already show. A
 * variable MAY however hold a credential reference, which makes a data-supplied
 * {@code ${vars:...}} an indirection to one — so
 * {@code ApiCallExecutor#resolveGuardedVariables} calls this again after
 * variable expansion, with the configured template expanded the same way. This
 * class is unchanged by that: it only ever compares the references of a
 * configured value against the references of a rendered one.
 * <p>
 * The builder parameters of an LLM task, a cascade step and a cascade judge are
 * resolved the same way — by {@code ChatModelRegistry}, after templating — so
 * {@link #requireConfiguredParameters} applies this rule to them too.
 */
public final class ConfigReferenceGuard {

    /**
     * The references resolved after templating that release a credential:
     * {@code ${vault:...}}, {@code ${eddivault:...}}, {@code ${connection:...}} and
     * {@code ${caller:...}}, each up to the first closing brace (an empty body
     * included). Found by {@link #findReferences}, never by a regex {@code find()}:
     * that rescans the rest of the text at every unterminated opener.
     */
    private static final String[] CREDENTIAL_OPENERS = {"${vault:", "${eddivault:", "${connection:", "${caller:"};

    /**
     * A global variable reference: not a credential, but a variable may hold one.
     */
    private static final String[] VARS_OPENERS = {"${vars:"};

    /**
     * {@code {properties.name}} and {@code properties.name} inside a template
     * expression.
     */
    private static final Pattern PROPERTY_ACCESS = Pattern.compile("properties\\.([A-Za-z0-9_\\-]+)");

    private ConfigReferenceGuard() {
    }

    /**
     * The refusal, worded for whoever reads it next — a human admin, an agent
     * designer or an LLM that wrote the request. It says what happened, that
     * retrying with the same text cannot work whoever typed it, and what to do
     * instead, <em>generically</em>: this class knows no endpoint, so it names the
     * two routes that exist everywhere rather than a particular field.
     */
    static String refusal(String location, String reference) {
        return location + " contains the reference " + reference
                + ", which the agent configuration does not write there: it came from conversation data (user input, a model reply,"
                + " an API response or client context). References are only resolved where the configuration wrote them,"
                + " so the call is refused. Retrying with the same text cannot succeed, whoever typed it."
                + " Instead, send the credential's NAME in a field the endpoint documents for that (for example a vaultKeyName"
                + " field takes the bare name, not a ${vault:...} reference), or edit with a partial update that does not repeat"
                + " the credential at all. Never put a ${vault:...}, ${connection:...} or ${caller:...} reference in a request body.";
    }

    /**
     * @param template
     *            the configured value of the field, before templating
     * @param rendered
     *            the same value after templating, before any reference is resolved
     * @param location
     *            human-readable field name for the error, e.g. "a request body"
     * @param templateData
     *            the data the template was rendered with
     * @param conversationProperties
     *            the live properties of the conversation, carrying the provenance
     *            marker that {@code templateData} has already flattened away
     * @throws IllegalArgumentException
     *             if {@code rendered} holds a credential reference the
     *             configuration did not write
     */
    public static void requireConfiguredReferences(String template, String rendered, String location, Map<String, Object> templateData,
                                                   Map<String, Property> conversationProperties) {
        if (rendered == null || !rendered.contains("${")) {
            return;
        }
        Set<String> allowed = references(template);
        allowed.addAll(autoVaultReferences(template, templateData, conversationProperties));
        for (String reference : references(rendered)) {
            if (!allowed.contains(reference)) {
                throw new ConfigReferenceRefusedException(refusal(location, reference));
            }
        }
    }

    /**
     * Refuses a {@code ${vars:…}} the template engine did not hand back as the
     * configuration wrote it. It drops empty segments of a dotted name, so
     * {@code ${vars:a..b}} arrives as {@code ${vars:a.b}}, which is another
     * variable. The credential references need no such check: a changed one is not
     * in the configuration and is refused for that.
     */
    static void requireVariablesAsWritten(String template, String rendered, String location) {
        Set<String> written = variableReferences(template);
        for (String reference : written) {
            String name = reference.substring(VARS_OPENERS[0].length(), reference.length() - 1);
            String kept = Arrays.stream(name.split("\\.")).filter(segment -> !segment.isEmpty()).collect(Collectors.joining("."));
            String changed = VARS_OPENERS[0] + kept + "}";
            if (!kept.equals(name) && !written.contains(changed) && rendered != null && rendered.contains(changed)) {
                throw new ConfigReferenceRefusedException(location + " contains the variable reference " + reference
                        + ", whose name has an empty part (two dots in a row, or a dot at an end). Templating does not keep such a name, so the "
                        + "call is not sent. Rename the variable.");
            }
        }
    }

    /**
     * {@link #requireConfiguredReferences} over every rendered parameter of a model
     * client, plus the {@code ${vars:…}} indirection.
     * <p>
     * The builder parameters of an LLM task, a cascade step and a cascade judge are
     * all resolved by {@code ChatModelRegistry} after templating — global variables
     * first, then {@code ${vault:…}} — so a reference conversation data put into
     * one used to be resolved with no grant check and handed to the provider
     * client. The httpcall path guards {@code ${vars:…}} by guarding again after
     * expansion; here expansion happens later, in the registry, so a data-supplied
     * variable reference is refused outright.
     *
     * @param configured
     *            the parameters as configured, before templating
     * @param rendered
     *            the same parameters after templating
     * @param exempt
     *            keys that are never resolved (the prompts) and so may carry
     *            reference-shaped text from the conversation
     * @param what
     *            the owner of the parameters, for the message (e.g. {@code "LLM"})
     * @throws IllegalArgumentException
     *             naming the first parameter that carries a reference its template
     *             did not write
     */
    public static void requireConfiguredParameters(Map<String, String> configured, Map<String, String> rendered, Set<String> exempt,
                                                   String what, Map<String, Object> templateData, Map<String, Property> conversationProperties) {
        if (rendered == null) {
            return;
        }
        for (var entry : rendered.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if ((exempt != null && exempt.contains(key)) || value == null || !value.contains("${")) {
                continue;
            }
            String template = configured != null ? configured.get(key) : null;
            String location = what + " parameter '" + key + "'";
            requireConfiguredReferences(template, value, location, templateData, conversationProperties);
            Set<String> configuredVariables = variableReferences(template);
            for (String reference : findReferences(value, VARS_OPENERS)) {
                if (!configuredVariables.contains(reference)) {
                    throw new ConfigReferenceRefusedException(refusal(location, reference));
                }
            }
        }
    }

    /**
     * The {@code ${vars:…}} references {@code template} writes — matched as whole
     * references, like {@link #references}, not as substrings.
     */
    private static Set<String> variableReferences(String template) {
        return new LinkedHashSet<>(findReferences(template, VARS_OPENERS));
    }

    private static Set<String> references(String value) {
        return new LinkedHashSet<>(findReferences(value, CREDENTIAL_OPENERS));
    }

    /**
     * Every reference in {@code value} that starts with one of {@code openers}, in
     * order, each running to the FIRST closing brace after its opener (a nested
     * opener is part of the body) and with an empty body allowed — the matches the
     * former regex gave, found in one forward pass. The next closing brace is
     * searched for once and remembered; when there is none, no later opener can
     * close either, so scanning stops. The regex retried every unterminated opener
     * and rescanned the whole remainder each time: quadratic in a value a
     * conversation can make long.
     */
    static List<String> findReferences(String value, String[] openers) {
        List<String> found = new ArrayList<>();
        if (value == null) {
            return found;
        }
        int length = value.length();
        int from = 0;
        int nextClose = -2;
        while (from < length) {
            int start = value.indexOf("${", from);
            if (start < 0) {
                break;
            }
            int bodyStart = -1;
            for (String opener : openers) {
                if (value.startsWith(opener, start)) {
                    bodyStart = start + opener.length();
                    break;
                }
            }
            if (bodyStart < 0) {
                from = start + 1;
                continue;
            }
            if (nextClose == -2 || (nextClose >= 0 && nextClose < bodyStart)) {
                nextClose = value.indexOf('}', bodyStart);
            }
            if (nextClose < 0) {
                break;
            }
            found.add(value.substring(start, nextClose + 1));
            from = nextClose + 1;
        }
        return found;
    }

    /**
     * The auto-vault references of the properties {@code template} names.
     * <p>
     * A property qualifies only when {@code SecretPropertyVault} wrote its value —
     * the {@link Property#getAutoVaulted()} marker, which that class is the only
     * writer of. This is a provenance test, not a shape test: the value a
     * {@code scope: "secret"} instruction stores is a plain conversation-scoped
     * string, character-for-character reproducible by anyone who can write a
     * property, so no amount of inspecting the value can establish where it came
     * from. Only a marker set at the moment of vaulting can.
     * <p>
     * <b>The marker is necessary, not sufficient.</b> The value must still be this
     * conversation's own auto-vault reference for the property the template names,
     * under this conversation's tenant: the per-write slot
     * {@code <agentId>.u<userHash>.<nonce>.<name>} of this conversation's agent,
     * user and property (see {@code AutoVaultedSecrets}), or — for a conversation
     * vaulted before slots became per-write — the legacy {@code <agentId>.<name>}.
     * The marker already implies all three, because {@code SecretPropertyVault}
     * derives them itself — so the comparison is redundant by construction and
     * deliberately kept anyway, as the bound that still holds if a marked
     * {@code Property} ever reaches memory from somewhere other than that method (a
     * restored document, a future writer). A marked property whose tenant has since
     * been rewritten under it fails this comparison and the call is refused, which
     * is the safe direction of that corner.
     * <p>
     * Built by string comparison rather than a pattern compiled per call, so there
     * is no dynamic regex to reason about.
     */
    private static Set<String> autoVaultReferences(String template, Map<String, Object> templateData,
                                                   Map<String, Property> conversationProperties) {
        Set<String> found = new LinkedHashSet<>();
        if (template == null || templateData == null || conversationProperties == null || conversationProperties.isEmpty()) {
            return found;
        }
        String agentId = agentId(templateData);
        if (agentId == null) {
            return found;
        }
        String userId = userId(templateData);
        String tenantId = tenantId(conversationProperties);
        Matcher access = PROPERTY_ACCESS.matcher(template);
        while (access.find()) {
            String name = access.group(1);
            Property property = conversationProperties.get(name);
            // Unmarked is refused. A property written from conversation data and one
            // written before the marker existed are the same null here, and one of the
            // two is the attack — see Property#getAutoVaulted for why the pair is failed
            // closed rather than grandfathered.
            if (property == null || !Boolean.TRUE.equals(property.getAutoVaulted())) {
                continue;
            }
            String value = property.getValueString();
            if (value == null) {
                continue;
            }
            // The legacy prefix too: a conversation property stored before the
            // ${eddivault:…} → ${vault:…} rename still holds the old spelling, and the
            // vault still resolves it.
            String body = value.startsWith("${vault:") && value.endsWith("}")
                    ? value.substring("${vault:".length(), value.length() - 1)
                    : value.startsWith("${eddivault:") && value.endsWith("}")
                            ? value.substring("${eddivault:".length(), value.length() - 1)
                            : null;
            if (body == null) {
                continue;
            }
            // The default tenant always, the requested one too. SecretPropertyVault
            // writes to the requested tenant only when it is the agent's own space's
            // (with workspaces enforced) and falls back to default otherwise, so a
            // reference it wrote is under one of the two.
            String keyName = keyNameUnder(body, SecretReference.DEFAULT_TENANT);
            if (keyName == null && !SecretReference.DEFAULT_TENANT.equals(tenantId)) {
                keyName = keyNameUnder(body, tenantId);
            }
            if (keyName == null) {
                continue;
            }
            if (keyName.equals(agentId + "." + name) || AutoVaultedSecrets.isSlotFor(keyName, agentId, userId, name)) {
                found.add(value);
            }
        }
        return found;
    }

    /**
     * Whether {@code template} names a property whose value was vaulted for this
     * conversation's user ({@link Property#getAutoVaulted()}).
     */
    static boolean namesAutoVaulted(String template, Map<String, Property> conversationProperties) {
        if (template == null || conversationProperties == null) {
            return false;
        }
        Matcher access = PROPERTY_ACCESS.matcher(template);
        while (access.find()) {
            Property property = conversationProperties.get(access.group(1));
            if (property != null && Boolean.TRUE.equals(property.getAutoVaulted())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The key name of a reference body under {@code tenantId}, or {@code null} when
     * the body names another tenant. A default-tenant reference is written in the
     * short form, without a prefix.
     */
    private static String keyNameUnder(String body, String tenantId) {
        String tenantPrefix = SecretReference.DEFAULT_TENANT.equals(tenantId) ? "" : tenantId + "/";
        if (!body.startsWith(tenantPrefix)) {
            return null;
        }
        String keyName = body.substring(tenantPrefix.length());
        // A tenant prefix where the short form was expected.
        return keyName.contains("/") ? null : keyName;
    }

    private static String userId(Map<String, Object> templateData) {
        if (templateData.get("userInfo") instanceof Map<?, ?> info && info.get("userId") != null) {
            return String.valueOf(info.get("userId"));
        }
        return null;
    }

    private static String agentId(Map<String, Object> templateData) {
        if (templateData.get("conversationInfo") instanceof Map<?, ?> info && info.get("agentId") != null) {
            return String.valueOf(info.get("agentId"));
        }
        return null;
    }

    /**
     * The conversation's tenant, read the same way {@code SecretPropertyVault}
     * reads it: the {@code valueString} of the {@code tenantId} property,
     * defaulting to {@code default}.
     */
    private static String tenantId(Map<String, Property> conversationProperties) {
        Property tenant = conversationProperties.get("tenantId");
        String tenantId = tenant != null ? tenant.getValueString() : null;
        // Trimmed, as SecretPropertyVault trims it when it picks the tenant to write
        // to.
        return tenantId != null && !tenantId.isBlank() ? tenantId.trim() : SecretReference.DEFAULT_TENANT;
    }
}
