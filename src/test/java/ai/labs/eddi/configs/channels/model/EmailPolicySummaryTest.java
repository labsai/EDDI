/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import ai.labs.eddi.configs.channels.model.ChannelTarget.ApprovalPolicy;
import ai.labs.eddi.configs.channels.model.EmailControl.OnRefused;
import ai.labs.eddi.configs.channels.model.EmailControl.RolePolicy;
import ai.labs.eddi.configs.channels.model.EmailControl.SendOut;
import ai.labs.eddi.configs.channels.model.EmailControl.SenderRole;
import ai.labs.eddi.configs.channels.model.EmailPolicySummary.Statement;
import ai.labs.eddi.configs.channels.model.EmailPolicySummary.View;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The plain-words policy of an email integration (email plan v3 §11): one
 * statement per fact, each read through the resolver the runtime uses.
 */
@DisplayName("EmailPolicySummary")
class EmailPolicySummaryTest {

    // --- Fixtures --------------------------------------------------------------

    private static Map<String, String> conversation() {
        return new HashMap<>(Map.of("mode", "conversation", "transport", "imap", "connection", "exo", "host", "outlook.office365.com",
                "smtpHost", "smtp.office365.com", "address", "eddi@contoso.com"));
    }

    private static Map<String, String> trigger() {
        return new HashMap<>(Map.of("mode", "trigger", "transport", "imap", "connection", "exo", "host", "outlook.office365.com",
                "address", "eddi@contoso.com"));
    }

    private static ChannelTarget agent(String name, ApprovalPolicy policy, String... readOnlyTools) {
        var target = new ChannelTarget();
        target.setName(name);
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId("agent-" + name);
        target.setApprovalPolicy(policy);
        if (readOnlyTools.length > 0) {
            target.setReadOnlyTools(List.of(readOnlyTools));
        }
        return target;
    }

    private static ChannelIntegrationConfiguration integration(Map<String, String> pc, EmailControl control, ChannelTarget... targets) {
        var config = new ChannelIntegrationConfiguration();
        config.setName("Mailbox");
        config.setChannelType("email");
        config.setPlatformConfig(pc);
        config.setEmailControl(control);
        config.setTargets(List.of(targets));
        config.setDefaultTargetName(targets.length == 0 ? null : targets[0].getName());
        return config;
    }

    private static EmailControl roles(List<SenderRole> senderRoles, Map<String, RolePolicy> policies) {
        return new EmailControl(senderRoles, policies);
    }

    private static List<String> codes(View view) {
        return view.summary().statements().stream().map(Statement::code).toList();
    }

    private static Optional<Statement> find(View view, String code, String paramName, Object paramValue) {
        return view.summary().statements().stream()
                .filter(s -> s.code().equals(code) && (paramName == null || paramValue.equals(s.params().get(paramName)))).findFirst();
    }

    private static Statement only(View view, String code, String paramName, Object paramValue) {
        return find(view, code, paramName, paramValue).orElseThrow(() -> new AssertionError(code + " " + paramName + "=" + paramValue
                + " missing from " + codes(view)));
    }

    // --- Tests -----------------------------------------------------------------

    @Test
    @DisplayName("the example of the plan: staff reach everything and need approval, customers reach support only, unknown mail is held")
    void planExample() {
        Map<String, String> pc = conversation();
        pc.put("senderAllowlist", "*@contoso.com,*@customer-a.com");
        var control = new EmailControl(null, new OnRefused(OnRefused.REVIEW, null, null), null,
                List.of(new SenderRole("staff", List.of("*@contoso.com")), new SenderRole("customer", List.of("*@customer-a.com"))),
                Map.of("staff", new RolePolicy(null, null, null, null, null),
                        "customer", new RolePolicy(List.of("support"), List.of("kb_search"), null, null, null)));
        View view = EmailPolicySummary.of(7, integration(pc, control, agent("support", ApprovalPolicy.ACTIONS, "kb_search"),
                agent("finance", ApprovalPolicy.ACTIONS)));

        assertEquals(7, view.version());
        assertEquals("conversation", view.mode());
        assertEquals(EmailPolicySummary.HELD, view.effective().notAllowlisted());
        only(view, "senders.allowlistHeld", null, null);
        // Unknown senders are held, but a mail that also fails authentication is
        // dropped: nothing to release.
        only(view, "senders.heldUnlessUnauthenticated", null, null);
        only(view, "roles.reachAll", "role", "staff");
        only(view, "roles.approvalActions", "role", "staff");
        Statement customerReach = only(view, "roles.reachOnly", "role", "customer");
        assertEquals(List.of("support"), customerReach.params().get("targets"));
        assertEquals("Role customer can reach only support.", customerReach.text());
        assertEquals(List.of("kb_search"), only(view, "roles.toolsOnly", "role", "customer").params().get("tools"));
        assertTrue(view.summary().text().contains("Role staff: their actions need approval."), view.summary().text());
        assertTrue(view.summary().text().contains("mail from unknown senders is held for review"), view.summary().text());
    }

    @Test
    @DisplayName("no roles: one statement says every sender who gets through reaches every target with the agent's own tools")
    void noRoles() {
        View view = EmailPolicySummary.of(1, integration(conversation(), null, agent("support", null)));

        assertFalse(view.effective().rolesActive());
        assertTrue(codes(view).contains("roles.none"));
        assertTrue(codes(view).stream().noneMatch(code -> code.startsWith("roles.") && !code.equals("roles.none")), codes(view).toString());
        assertTrue(codes(view).contains("senders.open"), "an empty allowlist admits everyone");
        assertTrue(codes(view).contains("replies.reviewNever"));
        assertTrue(codes(view).contains("sendOut.off"));
        assertNull(view.emailControl());
        assertEquals("none", view.targets().get(0).approvalPolicy(), "an unset policy reads as none, as the gate reads it");
        assertTrue(view.targets().get(0).defaultTarget());
    }

    @ParameterizedTest
    @EnumSource(ApprovalPolicy.class)
    @DisplayName("each approval policy has its own statement, for the target and for a role that reaches only it")
    void eachApprovalPolicy(ApprovalPolicy policy) {
        var control = roles(List.of(new SenderRole("staff", List.of("*@contoso.com"))),
                Map.of("staff", new RolePolicy(null, null, null, null, null)));
        View view = EmailPolicySummary.of(1, integration(conversation(), control, agent("desk", policy, "kb_search")));

        String suffix = switch (policy) {
            case NONE -> "None";
            case ACTIONS -> "Actions";
            case FIRST_CONTACT -> "FirstContact";
            case EVERY_TURN -> "EveryTurn";
        };
        only(view, "targets.approval" + suffix, "target", "desk");
        only(view, "roles.approval" + suffix, "role", "staff");
        assertEquals(policy.json(), view.targets().get(0).approvalPolicy());
        assertEquals(List.of("kb_search"), view.targets().get(0).readOnlyTools());
        // Read-only tools only matter where the gate asks at all.
        assertEquals(policy != ApprovalPolicy.NONE, find(view, "targets.readOnlyTools", "target", "desk").isPresent());
    }

    @Test
    @DisplayName("a role whose targets disagree is told it depends on the target, never a collapsed answer")
    void mixedApproval() {
        var control = roles(List.of(new SenderRole("staff", List.of("*@contoso.com")), new SenderRole("customer", List.of("*@x.com"))),
                Map.of("staff", new RolePolicy(List.of("*"), null, null, null, null),
                        "customer", new RolePolicy(List.of("support"), null, null, null, null)));
        View view = EmailPolicySummary.of(1, integration(conversation(), control, agent("support", ApprovalPolicy.NONE),
                agent("finance", ApprovalPolicy.EVERY_TURN)));

        only(view, "roles.approvalMixed", "role", "staff");
        only(view, "roles.approvalNone", "role", "customer");
        only(view, "targets.approvalNone", "target", "support");
        only(view, "targets.approvalEveryTurn", "target", "finance");
    }

    @Test
    @DisplayName("default without a policy is unrestricted; with one it is described like any role; an empty tool list means no tools")
    void defaultRole() {
        var unrestricted = EmailPolicySummary.of(1, integration(conversation(),
                roles(List.of(new SenderRole("staff", List.of("*@contoso.com"))), Map.of("staff", new RolePolicy(null, null, null, null, 5))),
                agent("desk", null)));
        Statement statement = only(unrestricted, "roles.unrestricted", "role", "default");
        assertTrue(statement.text().startsWith("Other authenticated senders"), statement.text());
        assertEquals(5, only(unrestricted, "roles.cap", "role", "staff").params().get("n"));
        assertFalse(find(unrestricted, "roles.reachAll", "role", "anonymous").isPresent(),
                "with requireAuthentication (always, in conversation mode) the anonymous role never runs");

        var narrowed = EmailPolicySummary.of(1, integration(conversation(),
                roles(List.of(), Map.of("default", new RolePolicy(List.of(), List.of(), null, null, null))), agent("desk", null)));
        assertTrue(narrowed.effective().rolesActive(), "a lone default policy is a restriction");
        only(narrowed, "roles.reachNone", "role", "default");
        only(narrowed, "roles.noTools", "role", "default");
    }

    @Test
    @DisplayName("held mail: unknown and unauthenticated senders, each on or off; the blocklist always drops")
    void heldMail() {
        Map<String, String> pc = trigger();
        pc.put("senderAllowlist", "*@contoso.com");
        pc.put("senderBlocklist", "spam@contoso.com");
        var held = EmailPolicySummary.of(1, integration(pc, new EmailControl(null, new OnRefused("review", "review", null), null),
                agent("desk", null)));
        assertTrue(codes(held).containsAll(List.of("senders.allowlistHeld", "senders.blocklist", "senders.unauthenticatedHeld")),
                codes(held).toString());
        assertFalse(codes(held).contains("senders.heldUnlessUnauthenticated"), "both held: a mail failing both is held, not dropped");
        assertEquals("review", held.effective().unauthenticated());

        var dropped = EmailPolicySummary.of(1, integration(pc, null, agent("desk", null)));
        assertTrue(codes(dropped).containsAll(List.of("senders.allowlistDropped", "senders.unauthenticatedDropped")),
                codes(dropped).toString());
        assertEquals("drop", dropped.effective().notAllowlisted());
        assertTrue(codes(dropped).contains("replies.none"), "trigger mode never replies");
    }

    @Test
    @DisplayName("requireAuthentication false: unauthenticated mail runs — with every tool without roles, as anonymous with none with them")
    void unauthenticatedRuns() {
        Map<String, String> pc = trigger();
        pc.put("requireAuthentication", "false");
        var open = EmailPolicySummary.of(1, integration(pc, null, agent("desk", null)));
        assertEquals("anonymous", open.effective().unauthenticated());
        assertTrue(codes(open).contains("senders.unauthenticatedRunsWithTools"));

        var withRoles = EmailPolicySummary.of(1, integration(pc,
                roles(List.of(new SenderRole("staff", List.of("*@contoso.com"))), Map.of("staff", new RolePolicy(null, null, null, null, null),
                        "anonymous", new RolePolicy(List.of("desk"), null, null, null, null))),
                agent("desk", null), agent("finance", null)));
        assertTrue(codes(withRoles).contains("senders.unauthenticatedRuns"));
        assertEquals(List.of("desk"), only(withRoles, "roles.reachOnly", "role", "anonymous").params().get("targets"));
        Statement noTools = only(withRoles, "roles.noTools", "role", "anonymous");
        assertTrue(noTools.text().startsWith("Unauthenticated senders"), noTools.text());
    }

    @Test
    @DisplayName("anonymous: never a group under its empty ceiling, and firstContact holds every mail, since it is always new")
    void anonymousAsTheRuntimeTreatsIt() {
        Map<String, String> pc = trigger();
        pc.put("requireAuthentication", "false");
        var group = new ChannelTarget();
        group.setName("team");
        group.setType(ChannelTarget.TargetType.GROUP);
        group.setTargetId("group-1");
        var control = roles(List.of(new SenderRole("staff", List.of("*@contoso.com"))),
                Map.of("staff", new RolePolicy(null, null, null, null, null)));
        View view = EmailPolicySummary.of(1, integration(pc, control, agent("desk", ApprovalPolicy.FIRST_CONTACT), group));

        assertEquals(List.of("desk"), only(view, "roles.reachOnly", "role", "anonymous").params().get("targets"));
        only(view, "roles.reachAll", "role", "staff");
        only(view, "roles.approvalEveryTurn", "role", "anonymous");
        // staff also reach the group, which has no email approval gate: the approval
        // depends on the target.
        only(view, "roles.approvalMixed", "role", "staff");
    }

    @Test
    @DisplayName("anonymous mail that reaches a held and an ungated target is told it depends on the target, never that every mail waits")
    void anonymousWithAnUngatedTarget() {
        Map<String, String> pc = trigger();
        pc.put("requireAuthentication", "false");
        var control = roles(List.of(new SenderRole("staff", List.of("*@contoso.com"))),
                Map.of("staff", new RolePolicy(null, null, null, null, null)));
        View view = EmailPolicySummary.of(1, integration(pc, control, agent("desk", ApprovalPolicy.EVERY_TURN), agent("faq", ApprovalPolicy.NONE)));

        only(view, "roles.approvalMixed", "role", "anonymous");
        assertFalse(find(view, "roles.approvalEveryTurn", "role", "anonymous").isPresent());
    }

    @Test
    @DisplayName("a reachable group is an ungated path: the approval of a role then depends on the target")
    void groupIsAnUngatedPath() {
        var group = new ChannelTarget();
        group.setName("team");
        group.setType(ChannelTarget.TargetType.GROUP);
        group.setTargetId("group-1");
        var control = roles(List.of(new SenderRole("staff", List.of("*@contoso.com"))),
                Map.of("staff", new RolePolicy(null, null, null, null, null)));

        View view = EmailPolicySummary.of(1, integration(conversation(), control, agent("desk", ApprovalPolicy.EVERY_TURN), group));

        only(view, "roles.approvalMixed", "role", "staff");
    }

    @Test
    @DisplayName("anonymous mail never reaches a target with allowedSenders; an empty allowlist holds nothing; a fractional reply window is not P0D")
    void anonymousAllowedSendersEmptyAllowlistAndWindow() {
        Map<String, String> pc = trigger();
        pc.put("requireAuthentication", "false");
        var restricted = agent("desk", ApprovalPolicy.EVERY_TURN);
        restricted.setAllowedSenders(List.of("boss@contoso.com"));
        var control = roles(List.of(new SenderRole("staff", List.of("*@contoso.com"))),
                Map.of("staff", new RolePolicy(null, null, null, null, null)));
        View view = EmailPolicySummary.of(1, integration(pc, control, restricted, agent("faq", ApprovalPolicy.NONE)));
        assertEquals(List.of("faq"), only(view, "roles.reachOnly", "role", "anonymous").params().get("targets"));

        Map<String, String> review = trigger();
        var onRefused = new EmailControl(null, new OnRefused("review", null, null), null);
        View emptyList = EmailPolicySummary.of(1, integration(review, onRefused, agent("desk", null)));
        assertFalse(codes(emptyList).contains("senders.heldUnlessUnauthenticated"), codes(emptyList).toString());

        var fractional = new EmailControl(List.of(new SenderRole("staff", List.of("*@contoso.com"))),
                Map.of("staff", new RolePolicy(null, null, null, true, null)),
                new SendOut(true, List.of("*@a.com"), null, null, null, null, null, "PT0.5S"), null);
        var clerk = agent("clerk", ApprovalPolicy.ACTIONS);
        clerk.setSendOutTarget(true);
        assertEquals("PT0.5S", EmailPolicySummary.of(1, integration(conversation(), fractional, clerk)).effective().sendOut().replyWindow());
    }

    @Test
    @DisplayName("held unauthenticated mail: a released one runs anonymously, so anonymous and a none target's read-only tools are named")
    void releasedAnonymousMail() {
        Map<String, String> pc = trigger();
        var control = new EmailControl(null, new OnRefused(null, "review", null), null, List.of(new SenderRole("staff", List.of("*@x.com"))),
                Map.of("staff", new RolePolicy(null, null, null, null, null)));
        View view = EmailPolicySummary.of(1, integration(pc, control, agent("desk", ApprovalPolicy.NONE, "kb_search")));

        assertTrue(only(view, "senders.unauthenticatedHeld", null, null).text().contains("read-only tools"));
        only(view, "roles.noTools", "role", "anonymous");
        only(view, "targets.readOnlyTools", "target", "desk");
    }

    @Test
    @DisplayName("reply review: each mode has its own statement")
    void replyReview() {
        for (EmailControl.ReplyReview mode : EmailControl.ReplyReview.values()) {
            var view = EmailPolicySummary.of(1, integration(conversation(), new EmailControl(null, mode, List.of("contoso.com")),
                    agent("desk", null)));
            String expected = switch (mode) {
                case NEVER -> "replies.reviewNever";
                case ALWAYS -> "replies.reviewAlways";
                case FIRST_CONTACT -> "replies.reviewFirstContact";
                case EXTERNAL -> "replies.reviewExternal";
            };
            assertTrue(codes(view).contains(expected), mode + ": " + codes(view));
            assertEquals(mode.json(), view.effective().replyReview());
        }
    }

    @Nested
    @DisplayName("send-out")
    class SendOutStatements {

        private ChannelTarget clerk() {
            var clerk = agent("clerk", ApprovalPolicy.ACTIONS);
            clerk.setSendOutTarget(true);
            return clerk;
        }

        private EmailControl control(Boolean enabled, Boolean staffMay, String approveInternal) {
            return new EmailControl(List.of(new SenderRole("staff", List.of("*@contoso.com"))),
                    Map.of("staff", new RolePolicy(null, null, null, staffMay, null)),
                    new SendOut(enabled, List.of("*@customer-a.com"), null, approveInternal, 7, null, null, null), List.of("contoso.com"));
        }

        @Test
        @DisplayName("on: who may ask, the internal approval and the cap")
        void on() {
            View view = EmailPolicySummary.of(1, integration(conversation(), control(true, true, "never"), clerk()));

            assertTrue(view.effective().sendOut().enabled());
            assertTrue(view.effective().sendOut().reachable());
            assertEquals("P14D", view.effective().sendOut().replyWindow());
            assertEquals(List.of("staff"), only(view, "sendOut.on", null, null).params().get("roles"));
            assertTrue(codes(view).contains("sendOut.internalNever"));
            assertEquals(7, only(view, "sendOut.cap", null, null).params().get("n"));
            only(view, "roles.sendOut", "role", "staff");
            only(view, "targets.sendOut", "target", "clerk");
            assertTrue(view.targets().get(0).sendOutTarget());
        }

        @Test
        @DisplayName("off: no mail goes to third parties, also when the role would allow it")
        void off() {
            View view = EmailPolicySummary.of(1, integration(conversation(), control(false, true, null), clerk()));

            assertTrue(codes(view).contains("sendOut.off"));
            assertFalse(find(view, "roles.sendOut", "role", "staff").isPresent());
        }

        @Test
        @DisplayName("on but unreachable: no role allows it, or no target sends out")
        void unreachable() {
            View noRole = EmailPolicySummary.of(1, integration(conversation(), control(true, false, null), clerk()));
            assertTrue(codes(noRole).contains("sendOut.unreachable"), codes(noRole).toString());
            assertFalse(noRole.effective().sendOut().reachable());
            assertTrue(codes(noRole).contains("sendOut.repliesToEarlier"), "an earlier send-out's answer still arrives: " + codes(noRole));
            assertTrue(noRole.summary().text().contains("while the agent that sent it is still a target"), noRole.summary().text());
            assertTrue(noRole.summary().text().contains("A target's own sender list does not apply to it."), noRole.summary().text());

            View noTarget = EmailPolicySummary.of(1, integration(conversation(), control(true, true, null), agent("desk", null)));
            assertTrue(codes(noTarget).contains("sendOut.unreachable"), codes(noTarget).toString());
            assertFalse(find(noTarget, "roles.sendOut", "role", "staff").isPresent());
        }

        @Test
        @DisplayName("per role, as grantsSendOut decides: a role that cannot reach the send-out target, or whose ceiling lacks sendMail, cannot ask")
        void perRole() {
            var sendOut = new SendOut(true, List.of("*@customer-a.com"), null, null, null, null, null, null);
            var narrowTargets = new EmailControl(List.of(new SenderRole("sales", List.of("*@contoso.com"))),
                    Map.of("sales", new RolePolicy(List.of("support"), null, null, true, null)), sendOut, List.of("contoso.com"));
            View notReached = EmailPolicySummary.of(1, integration(conversation(), narrowTargets, clerk(), agent("support", null)));
            assertTrue(codes(notReached).contains("sendOut.unreachable"), codes(notReached).toString());
            assertFalse(find(notReached, "roles.sendOut", "role", "sales").isPresent());

            var noSendMail = new EmailControl(List.of(new SenderRole("sales", List.of("*@contoso.com"))),
                    Map.of("sales", new RolePolicy(List.of("*"), List.of("search"), null, true, null)), sendOut, List.of("contoso.com"));
            View ceiling = EmailPolicySummary.of(1, integration(conversation(), noSendMail, clerk()));
            assertTrue(codes(ceiling).contains("sendOut.unreachable"), codes(ceiling).toString());

            var withSendMail = new EmailControl(List.of(new SenderRole("sales", List.of("*@contoso.com"))),
                    Map.of("sales", new RolePolicy(List.of("*"), List.of("search", "sendMail"), null, true, null)), sendOut, List.of("contoso.com"));
            View granted = EmailPolicySummary.of(1, integration(conversation(), withSendMail, clerk()));
            assertEquals(List.of("sales"), only(granted, "sendOut.on", null, null).params().get("roles"));
            only(granted, "roles.sendOut", "role", "sales");
            assertTrue(codes(granted).contains("sendOut.replies"), "allowReplies defaults to true");
            assertTrue(granted.summary().text().contains("A target's own sender list does not apply to it."), granted.summary().text());
        }

        @Test
        @DisplayName("the internal approval reads as the runtime reads it: absent is new")
        void internalDefault() {
            View view = EmailPolicySummary.of(1, integration(conversation(), control(true, true, null), clerk()));
            assertTrue(codes(view).contains("sendOut.internalNew"));
            assertEquals("new", view.effective().sendOut().approveInternal());
        }
    }

    @Test
    @DisplayName("group targets have no gate, a target's own sender list is named, and order is stable")
    void targetsAndOrder() {
        var group = new ChannelTarget();
        group.setName("board");
        group.setType(ChannelTarget.TargetType.GROUP);
        group.setTargetId("group-1");
        var desk = agent("desk", null);
        desk.setAllowedSenders(List.of("boss@contoso.com"));
        View view = EmailPolicySummary.of(1, integration(conversation(), null, desk, group));

        only(view, "targets.group", "target", "board");
        only(view, "targets.allowedSenders", "target", "desk");
        assertNull(view.targets().get(1).approvalPolicy());
        List<String> groups = new ArrayList<>();
        for (String code : codes(view)) {
            String prefix = code.substring(0, code.indexOf('.'));
            if (groups.isEmpty() || !groups.get(groups.size() - 1).equals(prefix)) {
                groups.add(prefix);
            }
        }
        assertEquals(List.of("senders", "roles", "targets", "replies", "sendOut"), groups);
    }

    @Test
    @DisplayName("every statement code the summary can emit has a Manager key (en.json), so the tab never shows a code untranslated")
    void everyCodeHasAManagerKey() throws Exception {
        String source = Files.readString(Path.of("src/main/java/ai/labs/eddi/configs/channels/model/EmailPolicySummary.java"));
        Matcher matcher = Pattern.compile("statement\\(\\s*\"([a-zA-Z]+)\\.([a-zA-Z]+)\"").matcher(source);
        JsonNode statements = new ObjectMapper().readTree(Path.of("ui/manager/src/i18n/locales/en.json").toFile()).path("mailControl")
                .path("policy").path("statement");
        int found = 0;
        List<String> missing = new ArrayList<>();
        while (matcher.find()) {
            found++;
            if (!statements.path(matcher.group(1)).path(matcher.group(2)).isTextual()) {
                missing.add(matcher.group(1) + "." + matcher.group(2));
            }
        }
        assertTrue(found > 30, "the source scan found " + found + " statement codes; did the call shape change?");
        assertEquals(List.of(), missing);
    }

    @Test
    @DisplayName("deterministic: the same configuration gives the same summary; every statement has a code and text; no count param")
    void deterministicAndWellFormed() throws Exception {
        var control = roles(List.of(new SenderRole("staff", List.of("*@contoso.com"))),
                new LinkedHashMap<>(Map.of("staff", new RolePolicy(null, List.of("a", "b", "c"), null, null, null))));
        var config = integration(conversation(), control, agent("desk", ApprovalPolicy.ACTIONS, "kb_search"));
        View first = EmailPolicySummary.of(1, config);
        View second = EmailPolicySummary.of(1, config);
        assertEquals(first.summary(), second.summary());
        assertEquals("Role staff may use only these tools: a, b and c.", only(first, "roles.toolsOnly", "role", "staff").text());
        for (Statement statement : first.summary().statements()) {
            assertTrue(statement.code().matches("(senders|roles|targets|replies|sendOut)\\.[a-zA-Z]+"), statement.code());
            assertFalse(statement.text().isBlank());
            assertFalse(statement.params().containsKey("count"), "a count param would bring plural rules into the locales");
        }
        // The answer serialises as the REST resource returns it.
        String json = new ObjectMapper().writeValueAsString(first);
        assertTrue(json.contains("\"statements\""), json);
        assertTrue(json.contains("\"approvalPolicy\":\"actions\""), json);
    }
}
