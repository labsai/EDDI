/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import ai.labs.eddi.modules.llm.impl.CascadeCredentialPolicy;
import ai.labs.eddi.utils.EndpointParameters;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Decides whether an edited configuration object sends its requests to a
 * different place than the object it replaces.
 * <p>
 * A literal credential an administrator stored was authorised for the
 * destination it sat next to. Editors cannot read it back, which is the whole
 * point of hiding it — so any path that keeps a hidden literal in place while
 * the fields around it change must ask this first, or it binds the hidden key
 * to a host the editor chose and the next turn sends it there. Two paths do:
 * <ul>
 * <li>agent upgrade and sync, which restore the target's own value into an
 * exported {@code ${vault:REDACTED}} placeholder
 * ({@code backup.impl.ScrubbedSecrets});</li>
 * <li>JSON Patch by a caller whose reads are redacted, which keeps every hidden
 * literal the patch does not touch ({@code ConfigJsonPatcher}).</li>
 * </ul>
 * One rule for both, so a field that counts as a destination on one path cannot
 * be overlooked on the other.
 */
public final class CredentialDestinations {

    private CredentialDestinations() {
    }

    /**
     * {@link #changedDestinationField} as a yes/no answer.
     */
    public static boolean changesDestination(Map<?, ?> sourceMap, Map<?, ?> targetMap, BiPredicate<String, String> replacedByTarget) {
        return changedDestinationField(sourceMap, targetMap, replacedByTarget) != null;
    }

    /**
     * The first field naming a destination whose value differs between the two
     * objects, or {@code null} when they send to the same place.
     * <p>
     * A destination field is one whose name ends like a URL
     * ({@code targetServerUrl}, {@code baseUrl}, {@code serverUrl}, {@code uri},
     * {@code apiEndpoint}, {@code smtpHost}, {@code hostname}), a {@code path} that
     * is an absolute URL on either side, or one that picks the vendor or the
     * connection ({@code type}, {@code storeType}, a {@code provider}, a
     * {@code port}, {@code useTls}, {@code region}): a key kept beside a changed
     * provider {@code type} is sent to that provider's default endpoint.
     * <p>
     * The fields of both sides are compared, not only the source's: dropping the
     * target's {@code baseUrl} sends to the provider's default endpoint instead,
     * which is a change of destination too. A URL is compared by its origin
     * ({@code scheme://host:port}), so a different path on the same host is the
     * same destination. A destination that is not a string — a number where a host
     * belongs — is the same only when it is equal on both sides.
     *
     * @param replacedByTarget
     *            given a source string and the target's value under the same key,
     *            whether the caller will itself replace the source string by that
     *            target string — such a field does not count as a change, because
     *            the request then goes where the target's does. It is consulted
     *            only when the target holds a string there: a source value with
     *            nothing to be replaced by is kept as it is, so it is compared like
     *            any other (a {@code baseUrl} the target lacks, carrying a
     *            {@code ${vault:…}} fragment, used to be skipped and then kept).
     *            {@code (source, target) -> false} when nothing is replaced.
     */
    public static String changedDestinationField(Map<?, ?> sourceMap, Map<?, ?> targetMap,
                                                 BiPredicate<String, String> replacedByTarget) {
        Set<String> keys = new LinkedHashSet<>();
        sourceMap.keySet().forEach(key -> keys.add(String.valueOf(key)));
        targetMap.keySet().forEach(key -> keys.add(String.valueOf(key)));
        for (String key : keys) {
            Object sourceValue = sourceMap.get(key);
            Object targetValue = targetMap.get(key);
            if (sourceValue instanceof String bound && targetValue instanceof String replacement
                    && replacedByTarget.test(bound, replacement)) {
                continue;
            }
            String sourceText = sourceValue instanceof String text ? text : null;
            String targetText = targetValue instanceof String text ? text : null;
            if (!isDestinationField(key, sourceText, targetText) || (sourceValue == null && targetValue == null)) {
                continue;
            }
            if (sourceText == null || targetText == null) {
                if (!Objects.equals(sourceValue, targetValue)) {
                    return key;
                }
                continue;
            }
            if (!Objects.equals(destinationOf(sourceText), destinationOf(targetText))) {
                return key;
            }
        }
        return null;
    }

    /**
     * The model call one {@code modelCascade} step of an LLM task makes, as the
     * fields that decide where it goes: the task's {@code parameters} with the
     * step's own merged over them, and the step's {@code type}, or the task's when
     * the step names none — how {@code CascadingModelExecutor} builds the step's
     * model. A step of another provider type inherits no credential, endpoint or
     * other destination field from its task ({@link #inheritsFromTask}), so its
     * model is its own parameters and type only.
     */
    public static Map<String, Object> cascadeStepModel(Map<?, ?> task, Map<?, ?> step) {
        Map<String, Object> model = new HashMap<>();
        if (inheritsFromTask(task, step)) {
            putAll(model, task.get("parameters"));
        }
        putAll(model, step.get("parameters"));
        Object type = step.get("type") != null ? step.get("type") : task.get("type");
        model.put("type", type);
        return model;
    }

    /**
     * Whether a cascade step inherits its task's credentials and endpoints: it
     * names no type, or the task's ({@link CascadeCredentialPolicy#sameProvider},
     * the rule the executor merges by). A step of another provider inherits only
     * vendor-neutral parameters, none of which is a credential or a destination.
     * <p>
     * A type that is still a template ({@code ${vars:…}}) is known only at run
     * time, where it may resolve to the task's provider, so it counts as
     * inheriting; so does a type that is not text.
     */
    public static boolean inheritsFromTask(Map<?, ?> task, Map<?, ?> step) {
        if (!(step.get("type") instanceof String stepType)) {
            return true;
        }
        if (!(task.get("type") instanceof String taskType) || isComputed(stepType) || isComputed(taskType)) {
            return true;
        }
        return CascadeCredentialPolicy.sameProvider(taskType, stepType);
    }

    private static boolean isComputed(String type) {
        return type.indexOf('{') >= 0;
    }

    /** The model call an LLM task makes itself: its parameters and its type. */
    public static Map<String, Object> taskModel(Map<?, ?> task) {
        Map<String, Object> model = new HashMap<>();
        putAll(model, task.get("parameters"));
        model.put("type", task.get("type"));
        return model;
    }

    /** The {@code modelCascade.steps} of an LLM task, or none. */
    public static List<Map<?, ?>> cascadeSteps(Map<?, ?> task) {
        List<Map<?, ?>> steps = new ArrayList<>();
        if (task.get("modelCascade") instanceof Map<?, ?> cascade && cascade.get("steps") instanceof List<?> list) {
            for (Object step : list) {
                if (step instanceof Map<?, ?> stepMap) {
                    steps.add(stepMap);
                }
            }
        }
        return steps;
    }

    /**
     * For a hidden credential kept in an LLM task's own {@code parameters}: the
     * first destination field of a source cascade step that inherits it and sends
     * it somewhere none of the target task's own model calls (the task itself or
     * one of its steps) sends, as {@code modelCascade/steps/<i>/<field>} — or
     * {@code null}.
     * <p>
     * A cascade step is built from the task's parameters with its own merged over
     * them, so the task's credential goes wherever any step points. Comparing only
     * the objects that enclose the credential missed that: a step added with its
     * own {@code baseUrl} or {@code type} changes no field of the task or of its
     * parameters, and the next turn sent the hidden key there. A step that names a
     * credential of its own under the same key does not inherit the task's, and
     * neither does a step of another provider type ({@link #inheritsFromTask}); the
     * same holds for the target's steps, which authorise only the destinations the
     * credential already reached.
     *
     * @param credentialKeys
     *            the parameter names under which the task holds the hidden
     *            credential
     * @param replacedByTarget
     *            as in {@link #changedDestinationField}
     */
    public static String changedCascadeDestination(Map<?, ?> sourceTask, Map<?, ?> targetTask, Set<String> credentialKeys,
                                                   BiPredicate<String, String> replacedByTarget) {
        List<Map<?, ?>> sourceSteps = cascadeSteps(sourceTask);
        if (sourceSteps.isEmpty() || credentialKeys.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> authorised = new ArrayList<>();
        authorised.add(taskModel(targetTask));
        for (Map<?, ?> step : cascadeSteps(targetTask)) {
            if (inheritsFromTask(targetTask, step) && inheritsAny(step, credentialKeys)) {
                authorised.add(cascadeStepModel(targetTask, step));
            }
        }
        for (int i = 0; i < sourceSteps.size(); i++) {
            Map<?, ?> step = sourceSteps.get(i);
            if (!inheritsFromTask(sourceTask, step) || !inheritsAny(step, credentialKeys)) {
                continue;
            }
            Map<String, Object> model = cascadeStepModel(sourceTask, step);
            String firstChanged = null;
            boolean sameAsOne = false;
            for (Map<String, Object> candidate : authorised) {
                String changed = changedDestinationField(model, candidate, replacedByTarget);
                if (changed == null) {
                    sameAsOne = true;
                    break;
                }
                if (firstChanged == null) {
                    firstChanged = changed;
                }
            }
            if (!sameAsOne) {
                return "modelCascade/steps/" + i + "/" + firstChanged;
            }
        }
        return null;
    }

    /** Whether a step leaves at least one of these task parameters to the task. */
    private static boolean inheritsAny(Map<?, ?> step, Set<String> credentialKeys) {
        Map<?, ?> own = step.get("parameters") instanceof Map<?, ?> parameters ? parameters : Map.of();
        for (String key : credentialKeys) {
            if (!(own.get(key) instanceof String value) || value.isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static void putAll(Map<String, Object> into, Object parameters) {
        if (parameters instanceof Map<?, ?> map) {
            map.forEach((key, value) -> into.put(String.valueOf(key), value));
        }
    }

    /**
     * Whether a field of this name (holding these values on either side) decides
     * where a request goes.
     */
    public static boolean isDestinationField(String key, String sourceValue, String targetValue) {
        String normalized = key.toLowerCase(Locale.ROOT);
        // Every key the shared endpoint rule knows (the LLM registry, the embedding
        // factory and the conversation summary ask it too: apiBase, api_base, ...).
        if (EndpointParameters.isEndpointKey(key)) {
            return true;
        }
        // Suffixes, not whole names: Vertex reads apiEndpoint, the vector stores
        // serverUrl, email smtpHost — a whole-name rule let an editor change
        // apiEndpoint beside a hidden key.
        if (normalized.endsWith("url") || normalized.endsWith("uri") || normalized.endsWith("endpoint") || normalized.endsWith("host")
                || normalized.endsWith("hostname")) {
            return true;
        }
        // The vendor and the connection: the same key and host under another
        // provider type, store type, port, TLS setting or region (the
        // OpenAI-compatible providers derive their base URL from region) is a
        // different server.
        if (normalized.equals("type") || normalized.equals("storetype") || normalized.endsWith("provider") || isPortField(key)
                || normalized.equals("usetls") || normalized.equals("region")) {
            return true;
        }
        // A relative path stays on the host its targetServerUrl names, which is
        // compared on its own; an absolute one is a destination in itself.
        return normalized.equals("path") && (isAbsolute(sourceValue) || isAbsolute(targetValue));
    }

    /**
     * {@code port}, or a name whose last word is {@code Port} ({@code smtpPort},
     * {@code proxy_port}) — but not {@code transport} or {@code report}.
     */
    private static boolean isPortField(String key) {
        return key.equalsIgnoreCase("port") || key.endsWith("Port") || key.toLowerCase(Locale.ROOT).endsWith("_port")
                || key.toLowerCase(Locale.ROOT).endsWith("-port");
    }

    /**
     * What a text of the caller's that holds a plaintext credential is compared as
     * where it is a destination: itself when it names an origin, because only that
     * is compared. Any other text is compared as a whole, credential included, so
     * it becomes one that equals no stored value: a changed destination.
     */
    public static String comparedWithoutCredential(String text) {
        if (originOf(text) != null) {
            return text;
        }
        return isAbsolute(text) ? "://" + NOT_COMPARED : NOT_COMPARED;
    }

    private static final String NOT_COMPARED = "<holds a credential>";

    /**
     * Where a value sends a request: the origin ({@code scheme://host:port}) of an
     * absolute URL — a different path on the same origin is the same destination —
     * and otherwise the value itself.
     */
    public static String destinationOf(String value) {
        String origin = originOf(value);
        return origin != null ? origin : value.trim();
    }

    /** {@code null} when the value does not name a host that can be read. */
    private static String originOf(String value) {
        String trimmed = value.trim();
        if (isAbsolute(trimmed)) {
            try {
                URI uri = URI.create(trimmed);
                if (uri.getHost() != null) {
                    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                    return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + ":" + effectivePort(scheme, uri.getPort());
                }
            } catch (IllegalArgumentException unparseable) {
                // a template or otherwise not a URI: compared as written
            }
        }
        return null;
    }

    /**
     * The port a request actually uses: an explicit default ({@code :443} on https)
     * and an omitted one are the same destination, and treating them as different
     * would replace a working credential with a placeholder.
     */
    private static int effectivePort(String scheme, int port) {
        if (port != -1) {
            return port;
        }
        return switch (scheme) {
            case "http", "ws" -> 80;
            case "https", "wss" -> 443;
            default -> -1;
        };
    }

    /**
     * Whether a value names its own host. At least as wide as the httpcalls
     * executor ({@code ApiCallExecutor.buildRequest}), which uses a request path
     * that starts with {@code http} as the whole URL and ignores
     * {@code targetServerUrl} — so {@code http:/host} and {@code https:host}, which
     * carry no {@code ://}, count as well. Case-insensitive, to be wider still.
     */
    static boolean isAbsolute(String value) {
        return value != null && (value.contains("://") || value.trim().toLowerCase(Locale.ROOT).startsWith("http"));
    }
}
