/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.rest;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Writes one administrative-action record to the audit ledger: the caller's
 * principal (or {@code anonymous}), the method, the path, the endpoint that
 * served it and the outcome. {@link AdminActionAuditFilter} records REST
 * requests through it; the MCP tools that act on a person without going through
 * REST — {@code delete_user_data}, {@code export_user_data} — record their
 * calls through it too, so an erasure has an actor on record whichever surface
 * it came through.
 * <p>
 * Never the request body, never the query string and never a change note (a
 * configuration write carries a keyed digest of its note instead, see
 * {@link #record(String, String, Map, String, int, String, String, String)}). A
 * value that names a person is replaced by the ledger's keyed pseudonym for
 * them, so erasing user X does not leave X in an immutable record. Records
 * carry no conversation, so they take no chain position; they are HMAC-signed
 * like every other entry, retrieved by agent-less queries such as the GDPR
 * export of the actor, and kept — pseudonymised, not redacted — when the actor
 * is erased.
 * <p>
 * Recording never throws: an action's outcome must not depend on whether it
 * could be written down. Switched by {@code eddi.audit.admin-actions.enabled}
 * (default {@code true}), for both surfaces.
 */
@ApplicationScoped
public class AdminActionRecorder {

    private static final Logger LOGGER = Logger.getLogger(AdminActionRecorder.class);

    /** Task type of an administrative-action record. */
    static final String TASK_TYPE = "admin";

    /** The method recorded for an MCP tool call, which has no HTTP method. */
    public static final String MCP_METHOD = "MCP";

    private final Instance<AuditLedgerService> ledger;
    private final Instance<SecurityIdentity> identity;
    private final boolean enabled;

    @Inject
    public AdminActionRecorder(Instance<AuditLedgerService> ledger, Instance<SecurityIdentity> identity,
            @ConfigProperty(name = "eddi.audit.admin-actions.enabled", defaultValue = "true") boolean enabled) {
        this.ledger = ledger;
        this.identity = identity;
        this.enabled = enabled;
    }

    /** Whether administrative actions are recorded at all. */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Records a REST request. A path parameter that {@linkplain #namesAPerson names
     * a person} is replaced in the path by its pseudonym.
     *
     * @param method
     *            the HTTP method
     * @param path
     *            the request path
     * @param pathParameters
     *            the matched path parameters, by name
     * @param resource
     *            the endpoint that served it, as {@code Class#method}
     * @param status
     *            the HTTP status of the response
     */
    public void record(String method, String path, Map<String, List<String>> pathParameters, String resource, int status) {
        record(method, path, pathParameters, resource, status, null, null);
    }

    /**
     * Like {@link #record(String, String, Map, String, int)}, linking the record to
     * the configuration change log: {@code resultUri} is the configuration version
     * the request produced (its {@code Location}) and {@code changesetId} the id
     * its change-log rows carry. Either may be {@code null}. Neither holds a body
     * or a note.
     *
     * @param resultUri
     *            an {@code eddi://} configuration URI; anything else is left out
     */
    public void record(String method, String path, Map<String, List<String>> pathParameters, String resource, int status, String resultUri,
                       String changesetId) {
        record(method, path, pathParameters, resource, status, resultUri, changesetId, null);
    }

    /**
     * Like {@link #record(String, String, Map, String, int, String, String)}, also
     * signing the change note the request's change-log rows carry: the record holds
     * {@code noteDigest}, the ledger's keyed digest of the note bound to
     * {@code changesetId} ({@link AuditLedgerService#noteDigest}), never the note.
     * An edited note in the change log then no longer matches a signed record.
     * Nothing is added without a changeset, without a note, or when the ledger does
     * not sign.
     */
    public void record(String method, String path, Map<String, List<String>> pathParameters, String resource, int status, String resultUri,
                       String changesetId, String note) {
        submit(method, resource, status, auditLedger -> pseudonymise(auditLedger, path, pathParameters), configUri(resultUri),
                changesetId, note);
    }

    /**
     * A configuration version URI, or {@code null}: a conversation or any other
     * location is not recorded.
     */
    static String configUri(String location) {
        if (location == null || !location.startsWith("eddi://ai.labs.") || location.startsWith("eddi://ai.labs.conversation")
                || location.length() > 512) {
            return null;
        }
        return location.replaceAll("\\p{Cntrl}", "");
    }

    /**
     * Records an MCP tool call that acts on a person, as {@value #MCP_METHOD}
     * {@code /mcp/<tool>/<pseudonym of the subject>}. The subject is pseudonymised
     * whole rather than matched against path segments, so an id containing a
     * {@code /} cannot leave part of itself in the record.
     *
     * @param tool
     *            the MCP tool name, such as {@code delete_user_data}
     * @param subjectUserId
     *            the user the call is about; {@code null} or blank when the call
     *            was refused before naming one
     * @param resource
     *            the tool method, as {@code Class#method}
     * @param status
     *            the outcome as the HTTP status the REST surface answers for it
     */
    public void recordToolCall(String tool, String subjectUserId, String resource, int status) {
        recordToolCall(tool, subjectUserId, List.of(), resource, status);
    }

    /**
     * Like {@link #recordToolCall(String, String, String, int)}, naming the
     * resources the call acted on: {@code /mcp/<tool>/<target>.../<pseudonym>}. A
     * target is a resource id, recorded as it is (with {@code /} and control
     * characters made harmless and the length bounded); a null or blank one is left
     * out.
     */
    public void recordToolCall(String tool, String subjectUserId, List<String> targets, String resource, int status) {
        recordToolCall(tool, subjectUserId, targets, resource, status, null, null);
    }

    /**
     * Like {@link #recordToolCall(String, String, List, String, int)}, linking the
     * record to the configuration change log the way a REST record is linked: the
     * tool call's {@code changesetId}, which every configuration version it wrote
     * carries (there are none when it wrote no configuration), and the keyed
     * {@code noteDigest} of its change note, if it had one.
     */
    public void recordToolCall(String tool, String subjectUserId, List<String> targets, String resource, int status, String changesetId,
                               String note) {
        StringBuilder targetPath = new StringBuilder();
        for (String target : targets == null ? List.<String>of() : targets) {
            if (target != null && !target.isBlank()) {
                targetPath.append('/').append(pathSegment(target));
            }
        }
        submit(MCP_METHOD, resource, status, auditLedger -> "/mcp/" + tool + targetPath
                + (subjectUserId == null || subjectUserId.isBlank() ? "" : "/" + auditLedger.pseudonymOf(subjectUserId)), null, changesetId,
                note);
    }

    /** The method recorded for something a request left for a person to finish. */
    public static final String LEFT_BEHIND_METHOD = "LEFT-BEHIND";

    /**
     * Records that a request finished but left something outside EDDI that a person
     * has to remove by hand, as {@value #LEFT_BEHIND_METHOD}
     * {@code /<root>/<what>...}: the caller, what was left and where. Each segment
     * is an id or a name of a place (a store type, a table), never a person and
     * never a value; it is made harmless and bounded like a tool call's target.
     *
     * @param root
     *            the resource root, such as {@code ragstore/rags}
     * @param segments
     *            what was left and where; null or blank ones are left out
     * @param resource
     *            the method that left it, as {@code Class#method}
     */
    public void recordLeftBehind(String root, List<String> segments, String resource) {
        StringBuilder path = new StringBuilder("/").append(root);
        for (String segment : segments == null ? List.<String>of() : segments) {
            if (segment != null && !segment.isBlank()) {
                path.append('/').append(pathSegment(segment));
            }
        }
        submit(LEFT_BEHIND_METHOD, resource, 200, auditLedger -> path.toString(), null, null, null);
    }

    /** The method recorded for a legacy channel connector put into service. */
    public static final String CHANNEL_APPROVED_METHOD = "CHANNEL-APPROVED";

    /**
     * Records that an administrator put a legacy channel connector of an agent into
     * service, as {@value #CHANNEL_APPROVED_METHOD}
     * {@code /administration/production/deploy/<agent>/<version>/<channel>}: the
     * deploy request's own record leaves its query string out, and with it the
     * approval. Never the connector's settings.
     *
     * @param actor
     *            the {@link #caller()} of that request; the approval is recorded
     *            after the deployment, on a thread that has none
     */
    public void recordChannelApproval(String actor, String agentId, Integer version, String channelId, String resource) {
        submit(CHANNEL_APPROVED_METHOD, resource, 200, auditLedger -> "/administration/production/deploy/" + pathSegment(agentId) + "/" + version
                + "/" + pathSegment(channelId), null, null, null, () -> actor);
    }

    static String pathSegment(String id) {
        // "%" first, so an id that already contains "%2F" cannot pass for one that
        // contained a "/" (the recorded segment stays unambiguous).
        String cleaned = id.strip().replace("%", "%25").replace("/", "%2F").replaceAll("\\p{Cntrl}", "?");
        return cleaned.length() > 128 ? cleaned.substring(0, 128) : cleaned;
    }

    private void submit(String method, String resource, int status, Function<AuditLedgerService, String> recordedPath, String resultUri,
                        String changesetId, String note) {
        submit(method, resource, status, recordedPath, resultUri, changesetId, note, this::caller);
    }

    private void submit(String method, String resource, int status, Function<AuditLedgerService, String> recordedPath, String resultUri,
                        String changesetId, String note, Supplier<String> actor) {
        if (!enabled) {
            return;
        }
        try {
            if (!ledger.isResolvable()) {
                return;
            }
            AuditLedgerService auditLedger = ledger.get();
            if (!auditLedger.isEnabled()) {
                return;
            }
            // The digest binds the note to its changeset; a note with no changeset has
            // no change-log rows to be checked against.
            String noteDigest = changesetId == null ? null : auditLedger.noteDigest(note, changesetId);
            auditLedger
                    .submit(buildEntry(method, recordedPath.apply(auditLedger), resource, status, actor.get(), resultUri, changesetId, noteDigest));
        } catch (Exception e) {
            // Recording an action must never change its outcome. Neither the path
            // (it can hold the raw id this record pseudonymises) nor the caller's
            // text is logged raw: line breaks are stripped so a request cannot forge
            // log records (CWE-117).
            LOGGER.warnf("Could not record administrative action %s %s in the audit ledger: %s", sanitize(method), sanitize(resource),
                    sanitize(e.toString()));
        }
    }

    /**
     * Whether a path parameter names a person, so its value must be pseudonymised
     * before it is written into the ledger.
     */
    static boolean namesAPerson(String parameterName) {
        String name = parameterName.toLowerCase(Locale.ROOT);
        return name.contains("user") || name.contains("principal") || name.contains("subject") || name.contains("email");
    }

    static String pseudonymise(AuditLedgerService auditLedger, String path, Map<String, List<String>> pathParameters) {
        if (pathParameters == null) {
            return path;
        }
        Set<String> people = new HashSet<>();
        for (var parameter : pathParameters.entrySet()) {
            if (namesAPerson(parameter.getKey())) {
                parameter.getValue().stream().filter(v -> v != null && !v.isEmpty()).forEach(people::add);
            }
        }
        if (people.isEmpty()) {
            return path;
        }
        // An id that contains a "/" (arriving as %2F) spans several segments of the
        // decoded path, so no single segment equals it. Replace it whole, on segment
        // boundaries and after the first segment, before the per-segment pass.
        for (String person : people) {
            if (person.indexOf('/') >= 0) {
                path = replaceSegmentSpan(auditLedger, path, person);
            }
        }
        // Whole path segments only, and never the first one (the resource root,
        // never a parameter): a user called "admin" must not rewrite the "/admin/"
        // prefix, nor a one-letter id every letter of the path.
        String[] segments = path.split("/", -1);
        int firstSegment = path.startsWith("/") ? 1 : 0;
        for (int i = firstSegment + 1; i < segments.length; i++) {
            if (people.contains(segments[i])) {
                segments[i] = auditLedger.pseudonymOf(segments[i]);
            }
        }
        return String.join("/", segments);
    }

    /**
     * Replaces each occurrence of a slash-containing {@code person} that starts at
     * a segment boundary after the first segment and ends at one.
     */
    private static String replaceSegmentSpan(AuditLedgerService auditLedger, String path, String person) {
        int firstSegmentEnd = path.indexOf('/', path.startsWith("/") ? 1 : 0);
        if (firstSegmentEnd < 0) {
            return path;
        }
        StringBuilder out = new StringBuilder();
        int from = 0;
        int at;
        while ((at = path.indexOf(person, from)) >= 0) {
            int end = at + person.length();
            boolean startsOnBoundary = at > firstSegmentEnd && path.charAt(at - 1) == '/';
            boolean endsOnBoundary = end == path.length() || path.charAt(end) == '/';
            if (startsOnBoundary && endsOnBoundary) {
                out.append(path, from, at).append(auditLedger.pseudonymOf(person));
                from = end;
            } else {
                out.append(path, from, at + 1);
                from = at + 1;
            }
        }
        return out.append(path, from, path.length()).toString();
    }

    static AuditEntry buildEntry(String method, String recordedPath, String resource, int status, String actor) {
        return buildEntry(method, recordedPath, resource, status, actor, null, null);
    }

    /**
     * The links are added only when present, so a record without them is the same
     * entry it always was. The canonical form sorts {@code input}'s keys, so adding
     * keys needs no new canonical-form version and old entries still verify.
     */
    static AuditEntry buildEntry(String method, String recordedPath, String resource, int status, String actor, String resultUri,
                                 String changesetId) {
        return buildEntry(method, recordedPath, resource, status, actor, resultUri, changesetId, null);
    }

    static AuditEntry buildEntry(String method, String recordedPath, String resource, int status, String actor, String resultUri,
                                 String changesetId, String noteDigest) {
        var input = new LinkedHashMap<String, Object>();
        input.put("method", method);
        input.put("path", recordedPath);
        input.put("resource", resource);
        if (resultUri != null) {
            input.put("resultUri", resultUri);
        }
        if (changesetId != null) {
            input.put("changesetId", changesetId);
        }
        if (noteDigest != null) {
            input.put("noteDigest", noteDigest);
        }
        Map<String, Object> output = Map.of("status", status);
        return new AuditEntry(UUID.randomUUID().toString(), null, null, null, actor, null, 0, AuditLedgerService.ADMIN_ACTION_TASK_ID, TASK_TYPE,
                0, 0, input, output, null, null, List.of("ADMIN_" + method), 0.0, Instant.now(), null, null);
    }

    /**
     * The principal a record of the current request names, or {@code anonymous}.
     */
    public String caller() {
        try {
            if (identity.isResolvable()) {
                SecurityIdentity current = identity.get();
                if (current != null && !current.isAnonymous() && current.getPrincipal() != null
                        && current.getPrincipal().getName() != null && !current.getPrincipal().getName().isBlank()) {
                    return current.getPrincipal().getName();
                }
            }
        } catch (RuntimeException e) {
            // No request-scoped identity here (e.g. a call outside a request).
        }
        return "anonymous";
    }
}
