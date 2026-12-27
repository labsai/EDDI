/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.variables;

import ai.labs.eddi.engine.cluster.events.IClusterEventBus;
import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.configs.variables.model.GlobalVariable;
import ai.labs.eddi.connections.model.ConnectionReference;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Resolves {@code ${vars:...}} references in configuration values at runtime
 * (late-binding). Supports two forms:
 * <ul>
 * <li><b>Short form:</b> {@code ${vars:keyName}} — uses the provided tenant
 * context (defaults to {@code "default"})</li>
 * <li><b>Full form:</b> {@code ${vars:tenantId/keyName}} — explicit tenant</li>
 * </ul>
 * <p>
 * Values are loaded from {@link IGlobalVariableStore} and cached per-tenant via
 * Caffeine with a configurable TTL. Cache invalidation is triggered by
 * {@link #invalidateCache()}, which also notifies downstream listeners (e.g.,
 * {@code ChatModelRegistry}).
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
public class GlobalVariableResolver {

    private static final Logger LOGGER = Logger.getLogger(GlobalVariableResolver.class);

    /**
     * Dual-format pattern matching both variable reference forms:
     * <ul>
     * <li>{@code ${vars:keyName}} — group(1) is null, group(2) is keyName</li>
     * <li>{@code ${vars:tenantId/keyName}} — group(1) is tenantId, group(2) is
     * keyName</li>
     * </ul>
     * Public so the space-reference check discovers variable tenants with the same
     * grammar this class resolves them with.
     */
    public static final Pattern VARS_PATTERN = Pattern.compile(
            "\\$\\{vars:(?:([a-zA-Z0-9_.\\-]+)/)?([a-zA-Z0-9_.\\-]+)\\}");

    private final IGlobalVariableStore store;
    private final int cacheTtlMinutes;

    /** Per-tenant variable cache: tenantId → (key → value). */
    private Cache<String, Map<String, String>> cache;

    /**
     * Listeners notified when the variable cache is invalidated. Used by downstream
     * caches (e.g., ChatModelRegistry) to evict stale model instances that were
     * built with old variable values.
     */
    private final List<Runnable> invalidationListeners = new CopyOnWriteArrayList<>();

    @Inject
    public GlobalVariableResolver(IGlobalVariableStore store,
            @ConfigProperty(name = "eddi.variables.cache-ttl-minutes", defaultValue = "2") int cacheTtlMinutes) {
        this.store = store;
        this.cacheTtlMinutes = cacheTtlMinutes;
    }

    @PostConstruct
    void init() {
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(cacheTtlMinutes))
                .maximumSize(32)
                .build();
        LOGGER.infof("GlobalVariableResolver initialized (cache TTL=%dmin)", cacheTtlMinutes);
        if (clusterEvents != null) {
            clusterEvents.subscribe(ClusterEvent.GLOBALVARS_CHANGED, event -> invalidateLocal());
            clusterEvents.onResync(this::invalidateLocal);
        }
    }

    /**
     * Cluster mode: announces variable changes to the other nodes. Field-injected
     * (null in tests built with {@code new}); a no-op on a single node.
     */
    @Inject
    IClusterEventBus clusterEvents;

    /**
     * Quick check whether a string contains any {@code ${vars:...}} reference.
     */
    public static boolean containsReference(String value) {
        return value != null && value.contains("${vars:");
    }

    /** How many nested {@code ${vars:…}} levels {@link #expandFully} follows. */
    static final int MAX_NESTING = 8;

    /**
     * The longest expansion {@link #expandFully} builds. Each pass can multiply the
     * length (a variable holding its own reference several times), so the nesting
     * cap alone still lets eight passes grow a short value exponentially. A
     * credential never comes near this.
     */
    static final int MAX_EXPANDED_LENGTH = 64 * 1024;

    /**
     * {@code value} with its {@code ${vars:…}} references expanded until none is
     * left, or until a pass changes nothing (a missing variable, a cycle),
     * {@link #MAX_NESTING} passes have run, or a pass would grow it past
     * {@link #MAX_EXPANDED_LENGTH} — then the last expansion within the budget,
     * which still holds a reference, is returned. The budget is enforced while a
     * pass is built ({@link #resolveValueWithin}), not after it, so no pass
     * allocates more than it. {@link #resolveValue} makes one pass, so a variable
     * holding {@code ${vars:inner}} would otherwise reach a caller with a reference
     * still in it — and a caller that binds a cache entry or a grant check to the
     * expansion must see the final credential, not an intermediate one (#1179). The
     * result may still contain a reference; such a caller refuses it.
     */
    public static String expandFully(GlobalVariableResolver resolver, String value) {
        String expanded = expand(resolver, value);
        if (ConnectionReference.contains(expanded)) {
            resolver.rememberConnectionVariables(value, expanded);
        }
        return expanded;
    }

    private static String expand(GlobalVariableResolver resolver, String value) {
        String current = value;
        for (int pass = 0; pass < MAX_NESTING && containsReference(current); pass++) {
            String next = resolver.resolveValueWithin(current, MAX_EXPANDED_LENGTH);
            if (next == null || next.equals(current)) {
                break;
            }
            current = next;
        }
        return current;
    }

    /**
     * The variables ({@code tenantId/key}) this node lately expanded to a
     * {@code ${connection:…}} reference. An MCP or A2A credential is expanded when
     * a turn starts and used later in it, so a check made at the call must also
     * count what the variable held then, not only what it holds now.
     */
    private final Cache<String, Boolean> connectionVariables = Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterWrite(Duration.ofHours(1)).build();

    /** Up to this many variables of one value are looked at one by one. */
    static final int MAX_ATTRIBUTED = 50;

    /**
     * Remembers the variables of {@code value} that supplied a connection reference
     * of {@code expanded}: those that expand to one on their own, or all of them
     * when that does not account for every reference — several supplied one
     * together, or a variable was changed meanwhile. More than
     * {@link #MAX_ATTRIBUTED} are all remembered, without expanding each.
     */
    // Not private: expandFully is handed the CDI proxy.
    void rememberConnectionVariables(String value, String expanded) {
        Map<String, String> all = new HashMap<>();
        Matcher matcher = VARS_PATTERN.matcher(value);
        while (matcher.find()) {
            all.putIfAbsent(variableId(matcher, GlobalVariable.DEFAULT_TENANT), matcher.group());
        }
        if (all.size() > MAX_ATTRIBUTED) {
            all.keySet().forEach(id -> connectionVariables.put(id, Boolean.TRUE));
            return;
        }
        Set<ConnectionReference> unaccounted = connectionsIn(expanded);
        unaccounted.removeAll(connectionsIn(value));
        Set<String> suppliers = new HashSet<>();
        for (Map.Entry<String, String> variable : all.entrySet()) {
            Set<ConnectionReference> own;
            try {
                own = connectionsIn(expand(this, variable.getValue()));
            } catch (AssembledReferenceException e) {
                own = Set.of(); // changed since: then a reference stays unaccounted for
            }
            if (!own.isEmpty()) {
                suppliers.add(variable.getKey());
                unaccounted.removeAll(own);
            }
        }
        for (String id : unaccounted.isEmpty() ? suppliers : all.keySet()) {
            connectionVariables.put(id, Boolean.TRUE);
        }
    }

    private static Set<ConnectionReference> connectionsIn(String value) {
        Set<ConnectionReference> found = new HashSet<>();
        ConnectionReference.findAll(value).forEach(match -> found.add(ConnectionReference.of(match)));
        return found;
    }

    private static String variableId(Matcher reference, String tenantId) {
        return (reference.group(1) != null ? reference.group(1) : tenantId) + "/" + reference.group(2);
    }

    /**
     * Whether one of the {@code ${vars:…}} references in {@code value} stands for a
     * {@code ${connection:…}} reference, directly or through other variables: now,
     * or when this node expanded it within the last hour. Read on every call, so a
     * variable that is changed counts with its new value at once.
     */
    public boolean namesConnection(String value) {
        // One pass without the length budget first, as an API call header is expanded.
        if (ConnectionReference.contains(resolveValue(value)) || ConnectionReference.contains(expandFully(this, value))) {
            return true;
        }
        Matcher matcher = VARS_PATTERN.matcher(value);
        while (matcher.find()) {
            if (connectionVariables.getIfPresent(variableId(matcher, GlobalVariable.DEFAULT_TENANT)) != null) {
                return true;
            }
        }
        return false;
    }

    /** Every {@code ${vars:…}} reference in {@code value}, in order. */
    public static Set<String> variableReferences(String value) {
        Set<String> found = new LinkedHashSet<>();
        if (containsReference(value)) {
            Matcher matcher = VARS_PATTERN.matcher(value);
            while (matcher.find()) {
                found.add(matcher.group());
            }
        }
        return found;
    }

    /**
     * The full-form references ({@code ${vars:tenantId/key}}) in {@code value}: the
     * ones that select a workspace other than the caller's context.
     * <p>
     * A short-form reference resolves in the tenant the caller passes, so one that
     * arrives through conversation data reveals nothing the agent's own
     * configuration could not show. A full-form one names its tenant itself, with
     * no membership check here (the resolver has no notion of who is asking), so a
     * resolver fed rendered text must only expand the full-form references the
     * configured template wrote. {@code ApiCallExecutor} enforces exactly that with
     * this method.
     */
    public static Set<String> explicitTenantReferences(String value) {
        Set<String> found = new HashSet<>();
        if (!containsReference(value)) {
            return found;
        }
        Matcher matcher = VARS_PATTERN.matcher(value);
        while (matcher.find()) {
            if (matcher.group(1) != null) {
                found.add(matcher.group());
            }
        }
        return found;
    }

    /**
     * Resolve all {@code ${vars:...}} references using the default tenant.
     *
     * @param value
     *            the value that may contain {@code ${vars:...}} references
     * @return the value with references replaced by stored values
     */
    public String resolveValue(String value) {
        return resolveValue(value, GlobalVariable.DEFAULT_TENANT);
    }

    /**
     * Resolve all {@code ${vars:...}} references in a single string value.
     * <p>
     * For {@code ${vars:key}} (short form), uses the provided {@code tenantId}. For
     * {@code ${vars:explicitTenant/key}} (full form), uses the explicit tenant.
     * <p>
     * Missing variables are left as-is (passthrough) so they can be reported by
     * downstream validation or logged for debugging.
     *
     * @param value
     *            the value that may contain {@code ${vars:...}} references
     * @param tenantId
     *            the tenant context for short-form references
     * @return the value with references replaced by stored values
     */
    public String resolveValue(String value, String tenantId) {
        return resolve(value, tenantId, Integer.MAX_VALUE);
    }

    /**
     * {@link #resolveValue(String)} with a length budget: {@code null} as soon as
     * the result being built would exceed {@code maxLength}, before it is allocated
     * further. For {@link #expandFully}, where one pass over many references to a
     * long variable could otherwise exhaust the heap.
     */
    public String resolveValueWithin(String value, int maxLength) {
        return resolve(value, GlobalVariable.DEFAULT_TENANT, maxLength);
    }

    private String resolve(String value, String tenantId, int maxLength) {
        if (!containsReference(value)) {
            return value == null || value.length() <= maxLength ? value : null;
        }
        if (tenantId == null) {
            tenantId = GlobalVariable.DEFAULT_TENANT;
        }

        Matcher matcher = VARS_PATTERN.matcher(value);
        StringBuilder result = new StringBuilder();
        List<String> substituted = new ArrayList<>();
        int copied = 0;

        while (matcher.find()) {
            String explicitTenant = matcher.group(1);
            String key = matcher.group(2);

            // Full form: ${vars:tenantId/key} → use explicit tenant
            // Short form: ${vars:key} → use the provided tenantId
            String effectiveTenant = explicitTenant != null ? explicitTenant : tenantId;

            Map<String, String> variables = loadVariables(effectiveTenant);
            String resolved = variables.get(key);
            // A missing variable leaves its reference as written.
            String replacement = resolved != null ? resolved : matcher.group(0);
            // Counted before anything is appended: the text since the last reference,
            // then the replacement. A result exactly at the budget is still built.
            if ((long) result.length() + (matcher.start() - copied) + replacement.length() > maxLength) {
                return null;
            }
            result.append(value, copied, matcher.start()).append(replacement);
            copied = matcher.end();
            if (resolved != null) {
                substituted.add(resolved);
                if (ConnectionReference.contains(resolved)) {
                    connectionVariables.put(effectiveTenant + "/" + key, Boolean.TRUE);
                }
            } else {
                LOGGER.debugf("Global variable not found: %s/%s — passing through unchanged",
                        effectiveTenant, key);
            }
        }
        if ((long) result.length() + (value.length() - copied) > maxLength) {
            return null;
        }
        result.append(value, copied, value.length());
        String out = result.toString();
        refuseAssembledReferences(value, substituted, out);
        return out;
    }

    /**
     * Any {@code ${scheme:...}} reference — vault, eddivault, connection, caller,
     * vars. What substitution must not be able to manufacture. Documents the
     * grammar {@link #referencesIn} implements; not matched directly, see there.
     */
    static final Pattern ANY_REFERENCE = Pattern.compile("\\$\\{[A-Za-z]+:[^}]*}");

    /**
     * Refuses a reference that exists only because substitution joined text.
     * <p>
     * Variables resolve before vault, connection and caller references, and every
     * check on those — agent grants, space membership, the reference guard in API
     * calls — runs against a configuration or against a variable's value. None of
     * them can see a reference that is split across two variables ({@code "${vau"}
     * and {@code "lt:t.finance…/key}"}) or across a variable and the surrounding
     * text ({@code "${"} + {@code "${vars:x}"}), and a variable can be edited after
     * the agent was deployed. So a reference in the result must already be present,
     * whole, in the value as written or in one substituted variable on its own;
     * anything else was assembled, and resolving it would hand a secret to whoever
     * arranged the pieces.
     *
     * @throws AssembledReferenceException when the result carries a reference
     * neither source contains
     */
    static void refuseAssembledReferences(String original, List<String> substituted, String result) {
        Set<String> formed = referencesIn(result);
        if (formed.isEmpty()) {
            return;
        }
        formed.removeAll(referencesIn(original));
        for (String value : substituted) {
            formed.removeAll(referencesIn(value));
        }
        if (!formed.isEmpty()) {
            LOGGER.warnf("Refused %d reference(s) assembled by joining global variables: %s", formed.size(), sanitize(formed.toString()));
            throw new AssembledReferenceException("A reference was assembled by joining global variables with the text around them ("
                    + formed.size() + " found). Each ${vault:...}, ${connection:...} or ${caller:...} reference must be written whole — in the "
                    + "configuration, or as the entire content of one variable.");
        }
    }

    /**
     * Every match of {@link #ANY_REFERENCE} in {@code value}, found in one forward
     * pass. {@code Matcher.find()} retried the pattern at every opener and, with no
     * closing brace after it, scanned the whole remaining text each time: a
     * variable value full of unterminated openers cost time quadratic in its length
     * on every expansion. Here the search for the closing brace never re-crosses
     * text: once none follows, no later opener can close either.
     */
    static Set<String> referencesIn(String value) {
        Set<String> found = new HashSet<>();
        if (value == null) {
            return found;
        }
        int length = value.length();
        int from = 0;
        while (true) {
            int open = value.indexOf("${", from);
            if (open < 0) {
                break;
            }
            int scheme = open + 2;
            int colon = scheme;
            while (colon < length && isAsciiLetter(value.charAt(colon))) {
                colon++;
            }
            if (colon == scheme || colon >= length || value.charAt(colon) != ':') {
                from = open + 1;
                continue;
            }
            int close = value.indexOf('}', colon + 1);
            if (close < 0) {
                break;
            }
            found.add(value.substring(open, close + 1));
            from = close + 1;
        }
        return found;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    /**
     * A reference that only exists because variable substitution joined text. See
     * {@link #refuseAssembledReferences}.
     */
    public static final class AssembledReferenceException extends IllegalArgumentException {
        public AssembledReferenceException(String message) {
            super(message);
        }
    }

    /**
     * Resolve all {@code ${vars:...}} references in a parameter map using the
     * default tenant. Values not containing references pass through unchanged.
     *
     * @param params
     *            the parameter map
     * @return a new map with references replaced
     */
    public Map<String, String> resolveAll(Map<String, String> params) {
        return resolveAll(params, GlobalVariable.DEFAULT_TENANT);
    }

    /**
     * Resolve all {@code ${vars:...}} references in a parameter map. Values not
     * containing references pass through unchanged.
     *
     * @param params
     *            the parameter map
     * @param tenantId
     *            the tenant context for short-form references
     * @return a new map with references replaced
     */
    public Map<String, String> resolveAll(Map<String, String> params, String tenantId) {
        if (params == null || params.isEmpty()) {
            return params;
        }

        var resolved = new HashMap<>(params);
        resolved.replaceAll((key, value) -> resolveValue(value, tenantId));
        return resolved;
    }

    /**
     * Get all global variables for the default tenant as a map suitable for
     * injection into the Qute template data model (the {@code {vars.<key>}}
     * namespace).
     *
     * @return a map of key → value (cast to Object for template compatibility)
     */
    public Map<String, Object> getTemplateData() {
        return getTemplateData(GlobalVariable.DEFAULT_TENANT);
    }

    /**
     * Get all global variables for a specific tenant as a map suitable for
     * injection into the template data model.
     *
     * @param tenantId
     *            the tenant to load variables for
     * @return a map of key → value (cast to Object for template compatibility)
     */
    public Map<String, Object> getTemplateData(String tenantId) {
        if (tenantId == null) {
            tenantId = GlobalVariable.DEFAULT_TENANT;
        }
        Map<String, String> variables = loadVariables(tenantId);
        return new HashMap<>(variables);
    }

    /**
     * Invalidate the cache for all tenants on this node and, in cluster mode,
     * announce the change so the other nodes drop theirs too. Called by the REST
     * store on writes. Also notifies all registered invalidation listeners.
     */
    public void invalidateCache() {
        invalidateLocal();
        if (clusterEvents != null) {
            clusterEvents.publish(ClusterEvent.GLOBALVARS_CHANGED, Map.of());
        }
    }

    /**
     * The local half of {@link #invalidateCache}: what a node does when another
     * node changed the variables — never re-published.
     */
    public void invalidateLocal() {
        cache.invalidateAll();
        LOGGER.info("Global variable cache invalidated");
        fireInvalidationListeners();
    }

    /**
     * Register a listener that is called whenever global variables change. Used by
     * downstream caches to perform surgical eviction.
     *
     * @param listener
     *            a callback to invoke on invalidation
     */
    public void registerInvalidationListener(Runnable listener) {
        invalidationListeners.add(listener);
    }

    private Map<String, String> loadVariables(String tenantId) {
        return cache.get(tenantId, store::getAll);
    }

    private void fireInvalidationListeners() {
        for (Runnable listener : invalidationListeners) {
            try {
                listener.run();
            } catch (Exception e) {
                LOGGER.warnf("Global variable invalidation listener failed: %s", e.getMessage());
            }
        }
    }
}
