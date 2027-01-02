/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import io.quarkus.security.Authenticated;
import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The escalation guard's path lists, held against the application's endpoints.
 * <p>
 * {@link EscalationGuard#GUARDED_PATHS} and
 * {@link EscalationGuard#CONFIG_PATHS} are deny-lists, and a deny-list kept by
 * hand drifts: three control endpoints whose siblings were guarded answered an
 * email-started turn (A1-1). So every {@code POST}, {@code PUT}, {@code PATCH}
 * and {@code DELETE} that an end user ({@code eddi-user}) may <em>not</em> call
 * must either be refused to an unapproved tainted request, or be listed in
 * {@link #REACHABLE} with the reason why a mail may reach it.
 * <p>
 * <b>Blind spot:</b> endpoints open to {@code eddi-user}, to any signed-in
 * caller or to everybody are outside the scan, because most of them are what a
 * conversation is made of. Some are not: the annotation admits a user and a
 * check <em>inside</em> the method decides who may really do it — an
 * administrator only ({@code PUT /documentlibrary/teams/{spaceId}/settings}),
 * or the owner, so that an administrator's credential reaches everybody's data
 * ({@code DELETE /usermemorystore/memories/{userId}}). No annotation says so; a
 * new endpoint of that shape has to be added by hand, to
 * {@link EscalationGuard} and to {@link #userTierControlActions}.
 */
@DisplayName("EscalationGuard — no admin or editor write is left unguarded by accident")
class EscalationGuardEndpointCoverageTest {

    private static final Map<Class<? extends Annotation>, String> WRITES = Map.of(POST.class, "POST", PUT.class, "PUT", PATCH.class, "PATCH",
            DELETE.class, "DELETE");

    private static final String TAINTS_SCHEDULE = "the schedule carries the origin taint, so every fire runs tainted and gated "
            + "(docs/email-integration.md)";
    private static final String STOPS_OWN_ONLY = "a check-back has to be cancellable; the resource itself refuses a tainted request for a "
            + "schedule no mail booked (TurnOrigin.mayStopSchedule)";
    private static final String EDITS_OWN_ONLY = "a mail may edit what a mail booked; for any other schedule the resource itself wants a "
            + "person's approval (EscalationGuard.mayEditSchedule)";
    private static final String TEAM_WORKSPACE = "a team's workspace: what a tainted turn files there is tainted itself";
    private static final String TEST_RUNS = "starts or stops a test run; every conversation of a tainted run is tainted";
    private static final String READS_ONLY = "changes nothing: a read that takes its input in a body";

    /** {@code METHOD /path} of each write a mail may reach, with the reason. */
    private static final Map<String, String> REACHABLE = reachable();

    private static Map<String, String> reachable() {
        Map<String, String> reachable = new LinkedHashMap<>();
        reachable.put("POST /schedulestore/schedules", TAINTS_SCHEDULE);
        reachable.put("PUT /schedulestore/schedules/{scheduleId}", EDITS_OWN_ONLY);
        reachable.put("DELETE /schedulestore/schedules/{scheduleId}", STOPS_OWN_ONLY);
        for (String action : List.of("dismiss", "enable", "fire", "retry")) {
            reachable.put("POST /schedulestore/schedules/{scheduleId}/" + action, TAINTS_SCHEDULE);
        }
        reachable.put("POST /groupstore/groups/{id}/currentversion", "changes nothing: a redirect to the group's latest version");
        reachable.put("POST /schedulestore/schedules/{scheduleId}/disable", STOPS_OWN_ONLY);
        reachable.put("POST /schedulestore/schedules/{scheduleId}/reset-conversation",
                "the schedule keeps firing, in a new conversation; an approval timeout is refused by the resource");
        String group = "/groupstore/groups/{groupId}";
        reachable.put("POST " + group + "/workspace/backlog", TEAM_WORKSPACE);
        reachable.put("POST " + group + "/workspace/backlog/{taskId}/bet/review", TEAM_WORKSPACE);
        reachable.put("POST " + group + "/workspace/cadences", TEAM_WORKSPACE);
        reachable.put("DELETE " + group + "/workspace/cadences/{cadenceId}", STOPS_OWN_ONLY);
        reachable.put("POST " + group + "/lessons/consolidation/run", TEAM_WORKSPACE);
        reachable.put("PUT " + group + "/lessons/consolidation/schedule", EDITS_OWN_ONLY);
        reachable.put("DELETE " + group + "/lessons/consolidation/schedule", STOPS_OWN_ONLY);
        reachable.put("POST /agenttests/runs", TEST_RUNS);
        reachable.put("POST /agenttests/runs/{runId}/cancel", TEST_RUNS);
        reachable.put("POST /administration/preview/template", READS_ONLY);
        reachable.put("POST /parser/{parserId}", READS_ONLY);
        reachable.put("POST /backup/export/{agentId}", "writes only a download archive of configuration a tainted turn can read anyway");
        reachable.put("POST /backup/export/{agentId}/preview", READS_ONLY);
        String review = "a reviewer's mark on user feedback; it changes no behaviour and can be set again";
        reachable.put("POST /ratings/review", review);
        reachable.put("PATCH /ratings/{ratingId}", review);
        return reachable;
    }

    @Test
    @DisplayName("every state-changing endpoint above the end-user tier is refused to a mail's turn, or listed as reachable with a reason")
    void everyControlWriteIsGuardedOrListed() throws Exception {
        Set<String> candidates = new TreeSet<>();
        Set<String> unguarded = new TreeSet<>();
        for (Class<?> type : EndpointSecurityAnnotationsTest.mainClasses()) {
            if (type.isInterface() || Modifier.isAbstract(type.getModifiers()) || !EndpointSecurityAnnotationsTest.isResource(type)) {
                continue;
            }
            for (Method method : type.getMethods()) {
                if (method.isBridge() || !EndpointSecurityAnnotationsTest.isResourceMethod(type, method)
                        || isOpenToEndUsers(type, method)) {
                    continue;
                }
                String path = pathOf(type, method);
                for (String verb : writesOf(type, method)) {
                    String endpoint = verb + " " + path;
                    candidates.add(endpoint);
                    if (EscalationGuard.refuseInbound(verb, sample(path), true, false).isEmpty()) {
                        unguarded.add(endpoint);
                    }
                }
            }
        }
        assertTrue(candidates.size() > 150, "the scan found only " + candidates.size() + " control writes — it is not seeing the application");

        Set<String> missing = new TreeSet<>(unguarded);
        missing.removeAll(REACHABLE.keySet());
        Set<String> stale = new TreeSet<>(REACHABLE.keySet());
        stale.removeAll(unguarded);
        assertTrue(missing.isEmpty() && stale.isEmpty(), "A turn that an email started can reach these admin/editor endpoints: " + missing
                + ". Add each to EscalationGuard.GUARDED_PATHS (never) or CONFIG_PATHS (only when a person approved the call), or to REACHABLE "
                + "here with the reason why a mail may call it. Listed as reachable, but refused or gone — remove them: " + stale);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "POST, /administration/team-budgets/transfers",
            "POST, /channelstore/discord/aabbccddee1122334455aa01/commands",
            "PUT, /administration/quotas/default",
            "POST, /administration/quotas/default/usage/reset",
            "PUT, /administration/model-prices",
            "POST, /llm/tools/costs/reset",
            "PATCH, /agents/aabbccddee1122334455aa01/state",
            "POST, /agents/aabbccddee1122334455aa01/health/reports",
            "PUT, /groupstore/groups/g1/budget/current-month",
            "POST, /channelstore/channels"})
    @DisplayName("spending, channel and approval-dropping writes are refused, approved or not")
    void neverEvenApproved(String method, String path) {
        assertEquals(Optional.of(EscalationGuard.REFUSAL), EscalationGuard.refuseInbound(method, path, true, true));
        assertTrue(EscalationGuard.refuseInbound(method, path, false, false).isEmpty(), "an untainted request is untouched");
        assertTrue(EscalationGuard.refuseInbound("GET", path, true, false).isEmpty(), "reading is not refused");
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "PATCH, /descriptorstore/descriptors/aabbccddee1122334455aa01",
            "DELETE, /admin/gdpr/alice",
            "DELETE, /conversationstore/conversations",
            "POST, /administration/cluster/caches/resync",
            "PUT, /administration/branding",
            "POST, /administration/production/upgradeconversations/aabbccddee1122334455aa01",
            "POST, /alerts/rules",
            "POST, /agentstore/agents"})
    @DisplayName("configuration and administration writes need a person's approval")
    void onlyWhenApproved(String method, String path) {
        assertEquals(Optional.of(EscalationGuard.CONFIG_REFUSAL), EscalationGuard.refuseInbound(method, path, true, false));
        assertTrue(EscalationGuard.refuseInbound(method, path, true, true).isEmpty());
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "POST, /agents/a1/start", "POST, /agents/c1", "POST, /agents/c1/cancel", "PUT, /agents/c1/rating",
            "PATCH, /conversationstore/conversations/c1",
            "PUT, /usermemorystore/memories", "POST, /propertiesstore/properties/alice", "POST, /groups/g1/conversations",
            "POST, /groups/g1/conversations/stream", "POST, /groups/g1/conversations/gc1/continue", "POST, /documentlibrary/documents",
            "GET, /usermemorystore/memories/alice", "GET, /admin/gdpr/alice", "GET, /admin/gdpr/a%2Fb",
            "POST, /groupstore/groups/g1/workspace/backlog", "POST, /v1/chat/completions"})
    @DisplayName("what a conversation is made of stays reachable")
    void conversationsStayReachable(String method, String path) {
        assertTrue(EscalationGuard.refuseInbound(method, path, true, false).isEmpty());
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "DELETE, /usermemorystore/memories/alice",
            "DELETE, /usermemorystore/memories/entry/aabbccddee1122334455aa01",
            "DELETE, /usermemorystore/self/memories",
            "DELETE, /propertiesstore/properties/alice",
            "DELETE, /conversationstore/conversations/aabbccddee1122334455aa01",
            "DELETE, /groups/g1/conversations/gc1",
            "PUT, /documentlibrary/teams/team:/sales/settings",
            "PUT, /documentlibrary/documents/ref-1/space",
            "GET, /admin/gdpr/alice/export",
            "HEAD, /admin/gdpr/alice/export",
            "GET, /admin/gdpr/a%2Fb/export",
            "GET, /admin/gdpr/a%252Fb%2Fc@example.com/export",
            "DELETE, /usermemorystore/memories/a%2Fb",
            "DELETE, /propertiesstore/properties/a%2Fb",
            "PUT, /documentlibrary/documents/store:%2F%2Fref-1/space",
            "DELETE, /groupstore/groups/g1/workspace/backlog/task-1"})
    @DisplayName("control actions behind a user-tier annotation, and the one guarded read, need a person's approval")
    void userTierControlActions(String method, String path) {
        assertEquals(Optional.of(EscalationGuard.CONFIG_REFUSAL), EscalationGuard.refuseInbound(method, path, true, false));
        assertTrue(EscalationGuard.refuseInbound(method, path, true, true).isEmpty());
        assertTrue(EscalationGuard.refuseInbound(method, path, false, false).isEmpty(), "an untainted request is untouched");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "/administration;x=a%2Fb/quotas/default",
            "/administration;x=a%252Fb/quotas;y=%2F/default",
            "/administration;x=1/quotas/default",
            "/administration%2Fquotas/default",
            "/x;a=%2F/../administration/quotas/default"})
    @DisplayName("a slash encoded inside a matrix parameter does not hide a path")
    void matrixParametersDoNotHideAPath(String path) {
        assertEquals(Optional.of(EscalationGuard.REFUSAL), EscalationGuard.refuseInbound("PUT", path, true, true));
    }

    // ── helpers ──

    /**
     * Whether {@code eddi-user}, any signed-in caller or everybody may call it. A
     * method-level annotation wins over one on the type declaring the method, as in
     * Quarkus.
     */
    private static boolean isOpenToEndUsers(Class<?> type, Method method) {
        List<Method> declarations = EndpointSecurityAnnotationsTest.declarations(type, method);
        List<Annotation> found = new ArrayList<>();
        for (Method declaration : declarations) {
            found.addAll(securityOf(declaration.getAnnotations()));
        }
        if (found.isEmpty()) {
            for (Method declaration : declarations) {
                found.addAll(securityOf(declaration.getDeclaringClass().getAnnotations()));
            }
        }
        if (found.isEmpty() || found.getFirst() instanceof DenyAll) {
            return false;
        }
        return !(found.getFirst() instanceof RolesAllowed roles) || List.of(roles.value()).contains("eddi-user");
    }

    private static List<Annotation> securityOf(Annotation[] annotations) {
        List<Annotation> security = new ArrayList<>();
        for (Annotation annotation : annotations) {
            if (annotation instanceof RolesAllowed || annotation instanceof PermitAll || annotation instanceof DenyAll
                    || annotation instanceof Authenticated) {
                security.add(annotation);
            }
        }
        return security;
    }

    private static Set<String> writesOf(Class<?> type, Method method) {
        Set<String> verbs = new TreeSet<>();
        for (Method declaration : EndpointSecurityAnnotationsTest.declarations(type, method)) {
            WRITES.forEach((annotation, verb) -> {
                if (declaration.isAnnotationPresent(annotation)) {
                    verbs.add(verb);
                }
            });
        }
        return verbs;
    }

    private static String pathOf(Class<?> type, Method method) {
        String root = EndpointSecurityAnnotationsTest.hierarchy(type).stream().filter(c -> c.isAnnotationPresent(Path.class))
                .map(c -> c.getAnnotation(Path.class).value()).findFirst().orElse("");
        String own = EndpointSecurityAnnotationsTest.declarations(type, method).stream().filter(m -> m.isAnnotationPresent(Path.class))
                .map(m -> m.getAnnotation(Path.class).value()).findFirst().orElse("");
        String path = ("/" + root + "/" + own).replaceAll("/{2,}", "/");
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    /** The path with every template parameter filled in. */
    private static String sample(String path) {
        return path.replaceAll("\\{[^}]*}", "x1");
    }
}
