/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import ai.labs.eddi.configs.channels.model.ChannelTarget.ApprovalPolicy;
import ai.labs.eddi.configs.channels.model.EmailControl.RolePolicy;
import ai.labs.eddi.configs.channels.model.EmailControl.SenderRole;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The policy of an email integration in plain words (email plan v3 §11): who
 * may write, what each sender role reaches, which targets ask for approval
 * before acting, how replies are reviewed and whether mail goes to third
 * parties. What {@code GET .../email-policy} and the MCP tool
 * {@code read_email_policy} answer, and what the Mail control tab shows.
 * <p>
 * <b>Derived, never stored.</b> A pure function of one stored version: every
 * statement is read through the same resolvers the runtime uses
 * ({@link EmailChannelSettings#from(ChannelIntegrationConfiguration)},
 * {@link ChannelTarget#effectiveApprovalPolicy()}, {@link EmailSendOut#of}), so
 * the summary cannot say something the gate does not do. No model writes it.
 * <p>
 * <b>Localisable.</b> Each {@link Statement} carries a stable {@code code}, the
 * {@code params} it names (role and target names, tool names, a number) and its
 * English {@code text}. The Manager renders {@code code} through its locale
 * files and falls back to {@code text}; MCP clients and the operator, which
 * have no locale files, read {@code text}. Names are data and never translated;
 * lists stay lists, so a client joins them the way its language does. No param
 * is called {@code count}, so no plural rules apply to it.
 */
public final class EmailPolicySummary {

    /** Held for a reviewer. */
    public static final String HELD = "review";
    /** Dropped. */
    public static final String DROPPED = "drop";
    /** Runs, anonymously and without memory. */
    public static final String RUNS_ANONYMOUSLY = "anonymous";

    private EmailPolicySummary() {
    }

    /**
     * The answer of {@code GET .../email-policy}.
     *
     * @param version
     *            the version of the integration it describes
     * @param mode
     *            {@code trigger} or {@code conversation}
     * @param emailControl
     *            the stored {@code emailControl} ({@code null}: none)
     * @param effective
     *            the gate settings with their defaults applied
     * @param targets
     *            each target's approval gate, as the runtime reads it
     * @param summary
     *            the plain-words summary
     */
    public record View(Integer version, String mode, EmailControl emailControl, Effective effective, List<TargetPolicy> targets,
            Summary summary) {
    }

    /**
     * The settings that decide who gets through, defaults applied.
     *
     * @param requireAuthentication
     *            only mail with an aligned DKIM pass runs
     * @param senderAllowlist
     *            empty: every sender may write
     * @param senderBlocklist
     *            always refused
     * @param notAllowlisted
     *            {@value #HELD} or {@value #DROPPED}: mail from a sender the
     *            allowlist does not name (only meaningful with a non-empty
     *            allowlist)
     * @param unauthenticated
     *            {@value #HELD}, {@value #DROPPED}, or {@value #RUNS_ANONYMOUSLY}
     *            when {@code requireAuthentication} is false
     * @param rolesActive
     *            whether sender roles apply at all
     * @param replyReview
     *            which replies wait for review ({@code never} in trigger mode)
     * @param sendOut
     *            the send-out settings, defaults applied
     */
    public record Effective(boolean requireAuthentication, List<String> senderAllowlist, List<String> senderBlocklist, String notAllowlisted,
            String unauthenticated, boolean rolesActive, String replyReview, SendOut sendOut) {
    }

    /**
     * {@link EmailSendOut.Effective}, with the reply window as an ISO-8601 duration
     * string.
     *
     * @param enabled
     *            on, with at least one outbound recipient
     * @param outboundRecipients
     *            the only addresses a send may go to
     * @param approveInternal
     *            {@code every}, {@code new} or {@code never}
     * @param maxPerDay
     *            sends per integration and UTC day
     * @param reachable
     *            enabled, a role allows it, and a target is a send-out target
     */
    public record SendOut(boolean enabled, List<String> outboundRecipients, String approveInternal, int maxPerDay, boolean copyRequester,
            boolean allowReplies, String replyWindow, List<String> internalDomains, boolean reachable) {
    }

    /**
     * One target's gate.
     *
     * @param approvalPolicy
     *            the effective policy ({@code none} when unset); {@code null} for a
     *            GROUP target, which has none
     * @param readOnlyTools
     *            the calls that run without the gate asking; empty when none
     * @param allowedSenders
     *            the target's own sender narrowing; empty when none
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TargetPolicy(String name, String type, String approvalPolicy, List<String> readOnlyTools, List<String> allowedSenders,
            boolean sendOutTarget, boolean defaultTarget) {
    }

    /**
     * The summary: every statement's text in one paragraph, and the statements.
     */
    public record Summary(String text, List<Statement> statements) {
    }

    /**
     * One sentence of the summary.
     *
     * @param code
     *            stable, {@code <group>.<what>}; the group is {@code senders},
     *            {@code roles}, {@code targets}, {@code replies} or {@code sendOut}
     * @param params
     *            the values the sentence names: strings, lists of strings, or a
     *            number
     * @param text
     *            the sentence in English
     */
    public record Statement(String code, Map<String, Object> params, String text) {
    }

    /**
     * The policy of {@code configuration}, an email integration, at
     * {@code version}.
     */
    public static View of(Integer version, ChannelIntegrationConfiguration configuration) {
        EmailChannelSettings settings = EmailChannelSettings.from(configuration);
        EmailControl control = configuration == null ? null : configuration.getEmailControl();
        List<ChannelTarget> targets = configuration == null || configuration.getTargets() == null ? List.of() : configuration.getTargets();
        String defaultTarget = configuration == null ? null : configuration.getDefaultTargetName();

        List<TargetPolicy> targetPolicies = new ArrayList<>();
        for (ChannelTarget target : targets) {
            if (target == null) {
                continue;
            }
            boolean group = target.getType() == ChannelTarget.TargetType.GROUP;
            targetPolicies.add(new TargetPolicy(target.getName(), target.getType() == null ? null : target.getType().name(),
                    group ? null : target.effectiveApprovalPolicy().json(), nonNull(target.getReadOnlyTools()),
                    nonNull(target.getAllowedSenders()), target.sendsOut(),
                    target.getName() != null && target.getName().equalsIgnoreCase(defaultTarget)));
        }

        boolean rolesActive = control != null && control.isActive();
        String notAllowlisted = settings.reviewsNotAllowlisted() ? HELD : DROPPED;
        String unauthenticated = !settings.requireAuthentication() ? RUNS_ANONYMOUSLY : settings.reviewsUnauthenticated() ? HELD : DROPPED;
        EmailSendOut.Effective sendOut = EmailSendOut.of(control);
        boolean sendOutReachable = sendOut.enabled() && !rolesAllowingSendOut(control, targets).isEmpty();
        Effective effective = new Effective(settings.requireAuthentication(), nonNull(settings.senderAllowlist()),
                nonNull(settings.senderBlocklist()), notAllowlisted, unauthenticated, rolesActive, settings.replyReview().json(),
                new SendOut(sendOut.enabled(), sendOut.outboundRecipients(), sendOut.approveInternal(), sendOut.maxPerDay(),
                        sendOut.copyRequester(), sendOut.allowReplies(), isoDuration(sendOut.replyWindow()), sendOut.internalDomains(),
                        sendOutReachable));

        List<Statement> statements = new ArrayList<>();
        sendersStatements(effective, statements);
        rolesStatements(control, effective, targets, statements);
        targetStatements(targetPolicies, HELD.equals(unauthenticated), statements);
        repliesStatements(settings, statements);
        sendOutStatements(effective.sendOut(), control, targets, statements);

        StringBuilder text = new StringBuilder();
        for (Statement statement : statements) {
            if (!text.isEmpty()) {
                text.append(' ');
            }
            text.append(statement.text());
        }
        return new View(version, settings.mode() == null ? null : settings.mode().id(), control, effective, List.copyOf(targetPolicies),
                new Summary(text.toString(), List.copyOf(statements)));
    }

    // --- Who may write ---------------------------------------------------------

    private static void sendersStatements(Effective effective, List<Statement> out) {
        if (effective.senderAllowlist().isEmpty()) {
            out.add(statement("senders.open", Map.of(), "Any sender may write: the allowlist is empty."));
        } else if (HELD.equals(effective.notAllowlisted())) {
            out.add(statement("senders.allowlistHeld", Map.of(),
                    "Only senders on the allowlist reach an agent; mail from unknown senders is held for review."));
        } else {
            out.add(statement("senders.allowlistDropped", Map.of(),
                    "Only senders on the allowlist reach an agent; mail from unknown senders is dropped."));
        }
        if (!effective.senderBlocklist().isEmpty()) {
            out.add(statement("senders.blocklist", Map.of(), "Mail from senders on the blocklist is always dropped."));
        }
        if (!effective.senderAllowlist().isEmpty() && HELD.equals(effective.notAllowlisted()) && DROPPED.equals(effective.unauthenticated())) {
            // Both checks are evaluated and a mail is held only when every check it fails
            // is set to review.
            out.add(statement("senders.heldUnlessUnauthenticated", Map.of(),
                    "Mail from an unknown sender that also fails authentication is dropped, not held: there is nothing to release."));
        }
        if (!effective.senderAllowlist().isEmpty() && HELD.equals(effective.notAllowlisted())
                && RUNS_ANONYMOUSLY.equals(effective.unauthenticated())) {
            // Mail that fails the allowlist is held whatever its authentication; a reviewer
            // who releases an unauthenticated one
            // gives it the anonymous run, restricted to the target's read-only tools.
            out.add(statement("senders.releasedAnonymously", Map.of(),
                    "An unauthenticated mail from an unknown sender is held; released, it runs anonymously with only the target's read-only tools."));
        }
        switch (effective.unauthenticated()) {
            case HELD -> out.add(statement("senders.unauthenticatedHeld", Map.of(),
                    "Mail whose sender cannot be authenticated (DKIM with DMARC alignment) is held for review; "
                            + "released, it runs anonymously with only the target's read-only tools."));
            case DROPPED -> out.add(statement("senders.unauthenticatedDropped", Map.of(),
                    "Mail whose sender cannot be authenticated (DKIM with DMARC alignment) is dropped."));
            default -> out.add(effective.rolesActive()
                    ? statement("senders.unauthenticatedRuns", Map.of(),
                            "Mail whose sender cannot be authenticated still runs, as role anonymous and without memory.")
                    : statement("senders.unauthenticatedRunsWithTools", Map.of(),
                            "Mail whose sender cannot be authenticated still runs, anonymously and without memory, with every tool its agent has."));
        }
    }

    // --- Sender roles ----------------------------------------------------------

    private static void rolesStatements(EmailControl control, Effective effective, List<ChannelTarget> targets, List<Statement> out) {
        if (!effective.rolesActive()) {
            out.add(statement("roles.none", Map.of(),
                    "There are no sender roles: every sender who gets through reaches every target with the agent's own tools."));
            return;
        }
        Map<String, RolePolicy> policies = control.getRolePolicies() == null ? Map.of() : control.getRolePolicies();
        Set<String> roles = new LinkedHashSet<>();
        if (control.getSenderRoles() != null) {
            for (SenderRole role : control.getSenderRoles()) {
                if (role != null && role.role() != null) {
                    roles.add(role.role());
                }
            }
        }
        roles.add(EmailSenderRoles.ROLE_DEFAULT);
        if (!DROPPED.equals(effective.unauthenticated())) {
            roles.add(EmailSenderRoles.ROLE_ANONYMOUS);
        }
        for (String role : roles) {
            roleStatements(role, policyOf(policies, role), targets, control, effective, out);
        }
    }

    private static void roleStatements(String role, RolePolicy policy, List<ChannelTarget> targets, EmailControl control, Effective effective,
                                       List<Statement> out) {
        boolean anonymous = EmailSenderRoles.ROLE_ANONYMOUS.equals(role);
        String subject = subjectOf(role);
        if (policy == null && !anonymous) {
            out.add(statement("roles.unrestricted", Map.of("role", role),
                    subject + " can reach every target, with the agent's own tools."));
        } else {
            List<ChannelTarget> reachable = reachable(role, policy, targets);
            List<String> reach = reachable.stream().map(target -> String.valueOf(target.getName()).strip()).toList();
            boolean namesTargets = policy != null && namedTargets(policy.targets()) != null;
            if (!namesTargets && reachable.size() == targets.stream().filter(target -> target != null).count()) {
                out.add(statement("roles.reachAll", Map.of("role", role), subject + " can reach every target."));
            } else if (reach.isEmpty()) {
                out.add(statement("roles.reachNone", Map.of("role", role), subject + " can reach no target."));
            } else {
                out.add(statement("roles.reachOnly", Map.of("role", role, "targets", reach),
                        subject + " can reach only " + join(reach) + "."));
            }
            if (anonymous || (policy.tools() != null && policy.tools().isEmpty())) {
                out.add(statement("roles.noTools", Map.of("role", role), subject + " may use no tools."));
            } else if (policy.tools() != null) {
                List<String> tools = List.copyOf(policy.tools());
                out.add(statement("roles.toolsOnly", Map.of("role", role, "tools", tools),
                        subject + " may use only these tools: " + join(tools) + "."));
            }
            if (policy != null && policy.maxTurnsPerSenderPerDay() != null && policy.maxTurnsPerSenderPerDay() > 0) {
                out.add(statement("roles.cap", Map.of("role", role, "n", policy.maxTurnsPerSenderPerDay()),
                        subject + ": daily mail limit per sender " + policy.maxTurnsPerSenderPerDay() + "."));
            }
        }
        approvalOfRole(role, subject, policy, targets, out);
        if (effective.sendOut().enabled() && sendsOut(role, policy, targets)) {
            out.add(statement("roles.sendOut", Map.of("role", role), subject + " may ask a send-out agent to mail a third party."));
        }
    }

    /**
     * The approval a role meets, from the targets it reaches: one statement when
     * they agree, one saying it depends on the target when they do not (the target
     * statements then say which).
     */
    private static void approvalOfRole(String role, String subject, RolePolicy policy, List<ChannelTarget> targets, List<Statement> out) {
        boolean anonymous = EmailSenderRoles.ROLE_ANONYMOUS.equals(role);
        Set<ApprovalPolicy> seen = new LinkedHashSet<>();
        // An anonymous mail that reaches a target holding nothing back: the approval
        // then depends on the target.
        boolean ungatedTarget = false;
        for (ChannelTarget target : reachable(role, policy, targets)) {
            if (target.getType() == ChannelTarget.TargetType.GROUP) {
                // A new group turn has no email approval gate: a reachable group is an ungated
                // path.
                ungatedTarget = true;
                continue;
            }
            ApprovalPolicy approval = target.effectiveApprovalPolicy();
            if (anonymous) {
                // An unauthenticated sender is always new, so firstContact holds every
                // mail; and with no tools, only the pause before the run matters.
                if (approval == ApprovalPolicy.FIRST_CONTACT) {
                    approval = ApprovalPolicy.EVERY_TURN;
                } else if (approval != ApprovalPolicy.EVERY_TURN) {
                    ungatedTarget = true;
                    continue;
                }
            }
            seen.add(approval);
        }
        if (seen.isEmpty()) {
            return;
        }
        if (seen.size() > 1 || (ungatedTarget && !seen.isEmpty())) {
            out.add(statement("roles.approvalMixed", Map.of("role", role),
                    subject + ": whether actions need approval depends on the target (see the targets)."));
            return;
        }
        switch (seen.iterator().next()) {
            case NONE -> out.add(statement("roles.approvalNone", Map.of("role", role),
                    subject + ": the agent acts without asking (only its own tool approvals apply)."));
            case ACTIONS -> out.add(statement("roles.approvalActions", Map.of("role", role), subject + ": their actions need approval."));
            case FIRST_CONTACT -> out.add(statement("roles.approvalFirstContact", Map.of("role", role),
                    subject + ": a sender's first mail waits for approval, and their actions need approval."));
            case EVERY_TURN -> out.add(statement("roles.approvalEveryTurn", Map.of("role", role),
                    subject + ": every mail waits for approval before the agent runs."));
        }
    }

    // --- Targets ---------------------------------------------------------------

    private static void targetStatements(List<TargetPolicy> targets, boolean releasesAnonymously, List<Statement> out) {
        for (TargetPolicy target : targets) {
            String name = String.valueOf(target.name());
            if (target.approvalPolicy() == null) {
                out.add(statement("targets.group", Map.of("target", name),
                        name + " is a group: a group turn never runs a tool that needs approval."));
            } else {
                switch (ApprovalPolicy.parse(target.approvalPolicy())) {
                    case NONE -> out.add(statement("targets.approvalNone", Map.of("target", name),
                            name + ": the agent acts without the email gate asking."));
                    case ACTIONS -> out.add(statement("targets.approvalActions", Map.of("target", name),
                            name + ": every action waits for approval, except read-only tools."));
                    case FIRST_CONTACT -> out.add(statement("targets.approvalFirstContact", Map.of("target", name),
                            name + ": a sender's first mail waits for approval; every action waits, except read-only tools."));
                    case EVERY_TURN -> out.add(statement("targets.approvalEveryTurn", Map.of("target", name),
                            name + ": every mail waits for approval before the agent runs; every action waits, except read-only tools."));
                }
                if ((releasesAnonymously || !"none".equals(target.approvalPolicy())) && !target.readOnlyTools().isEmpty()) {
                    out.add(statement("targets.readOnlyTools", Map.of("target", name, "tools", target.readOnlyTools()),
                            name + ": read-only tools that run without asking: " + join(target.readOnlyTools()) + "."));
                }
            }
            if (!target.allowedSenders().isEmpty()) {
                out.add(statement("targets.allowedSenders", Map.of("target", name),
                        name + " accepts only the senders it lists itself."));
            }
            if (target.sendOutTarget()) {
                out.add(statement("targets.sendOut", Map.of("target", name), name + " is a send-out target."));
            }
        }
    }

    // --- Replies and send-out --------------------------------------------------

    private static void repliesStatements(EmailChannelSettings settings, List<Statement> out) {
        if (!settings.replies()) {
            out.add(statement("replies.none", Map.of(), "Trigger mode: EDDI never replies to the sender."));
            return;
        }
        switch (settings.replyReview()) {
            case NEVER -> out.add(statement("replies.reviewNever", Map.of(), "Replies go out without review."));
            case ALWAYS -> out.add(statement("replies.reviewAlways", Map.of(), "Every reply waits for review before it is sent."));
            case FIRST_CONTACT -> out.add(statement("replies.reviewFirstContact", Map.of(),
                    "The reply to a sender's first mail waits for review before it is sent."));
            case EXTERNAL -> out.add(statement("replies.reviewExternal", Map.of(),
                    "A reply to an address outside the internal domains waits for review before it is sent."));
        }
    }

    private static void sendOutStatements(SendOut sendOut, EmailControl control, List<ChannelTarget> targets, List<Statement> out) {
        if (!sendOut.enabled()) {
            out.add(statement("sendOut.off", Map.of(), "No mail goes to third parties."));
            return;
        }
        if (!sendOut.reachable()) {
            out.add(statement("sendOut.unreachable", Map.of(),
                    "Send-out is on, but no role may ask for it or no target is a send-out target, so nothing is sent."));
            // An answer to a send-out made earlier is matched to its row, whatever the
            // roles allow now.
            if (sendOut.allowReplies()) {
                out.add(statement("sendOut.repliesToEarlier", Map.of(),
                        "An authenticated answer to a mail sent earlier, within the reply window and while the agent that sent it is "
                                + "still a target, still reaches a separate conversation without tools and waits for approval before the agent runs. A target's own sender list does not apply to it."));
            }
            return;
        }
        List<String> askers = rolesAllowingSendOut(control, targets);
        out.add(statement("sendOut.on", Map.of("roles", askers),
                "Send-out agents may mail only addresses on the outbound recipient list, when asked by " + join(askers)
                        + "; each send outside the internal domains is approved by a person."));
        switch (sendOut.approveInternal()) {
            case EmailSendOut.APPROVE_EVERY -> out.add(statement("sendOut.internalEvery", Map.of(), "Each internal send is approved too."));
            case EmailSendOut.APPROVE_NEVER -> out.add(statement("sendOut.internalNever", Map.of(), "Internal sends need no approval."));
            default -> out.add(statement("sendOut.internalNew", Map.of(), "The first send to an internal address is approved."));
        }
        out.add(statement("sendOut.cap", Map.of("n", sendOut.maxPerDay()), "Daily send limit: " + sendOut.maxPerDay() + "."));
        if (sendOut.allowReplies()) {
            out.add(statement("sendOut.replies", Map.of(),
                    "A recipient's answer reaches a separate conversation without tools, also from outside the allowlist, "
                            + "and waits for approval before the agent runs. A target's own sender list does not apply to it."));
        }
    }

    // --- Helpers ---------------------------------------------------------------

    /**
     * The named roles that can actually have a send-out agent mail a third party:
     * {@code sendOut: true}, a send-out AGENT target among those they reach, and
     * {@value EmailSendOut#TOOL_NAME} within their tool ceiling (as
     * {@code EmailInboundProcessor.grantsSendOut} and the ceiling decide).
     * {@code default} and {@code anonymous} never may.
     */
    static List<String> rolesAllowingSendOut(EmailControl control, List<ChannelTarget> targets) {
        List<String> roles = new ArrayList<>();
        if (control == null || control.getRolePolicies() == null) {
            return roles;
        }
        control.getRolePolicies().forEach((role, policy) -> {
            if (role != null && sendsOut(role.strip(), policy, targets)) {
                roles.add(role.strip());
            }
        });
        return roles;
    }

    private static boolean sendsOut(String role, RolePolicy policy, List<ChannelTarget> targets) {
        if (policy == null || !Boolean.TRUE.equals(policy.sendOut()) || EmailSenderRoles.RESERVED_ROLES.contains(role)) {
            return false;
        }
        if (policy.tools() != null && policy.tools().stream().noneMatch(tool -> tool != null && EmailSendOut.TOOL_NAME.equals(tool.strip()))) {
            return false;
        }
        return reachable(role, policy, targets).stream()
                .anyMatch(target -> target.getType() != ChannelTarget.TargetType.GROUP && target.sendsOut());
    }

    /**
     * The targets a role's mail may be routed to, as
     * {@code EmailSenderRoleResolver.Resolved.allowsTarget} decides: the named ones
     * (all for none or {@code "*"}), never a GROUP under a tool ceiling — which
     * {@code anonymous} always has.
     */
    private static List<ChannelTarget> reachable(String role, RolePolicy policy, List<ChannelTarget> targets) {
        List<String> named = policy == null ? null : namedTargets(policy.targets());
        boolean ceiling = EmailSenderRoles.ROLE_ANONYMOUS.equals(role) || (policy != null && policy.tools() != null);
        List<ChannelTarget> reachable = new ArrayList<>();
        for (ChannelTarget target : targets) {
            if (target == null || (ceiling && target.getType() == ChannelTarget.TargetType.GROUP)) {
                continue;
            }
            if (EmailSenderRoles.ROLE_ANONYMOUS.equals(role) && !nonNull(target.getAllowedSenders()).isEmpty()) {
                // allowedSenders refuses every sender it does not match, and every
                // unauthenticated one.
                continue;
            }
            String name = String.valueOf(target.getName()).strip();
            if (named == null || named.stream().anyMatch(name::equalsIgnoreCase)) {
                reachable.add(target);
            }
        }
        return reachable;
    }

    private static RolePolicy policyOf(Map<String, RolePolicy> policies, String role) {
        RolePolicy exact = policies.get(role);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, RolePolicy> entry : policies.entrySet()) {
            if (entry.getKey() != null && entry.getKey().strip().equals(role)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * The target names a policy names; {@code null} for all of them (absent or
     * {@code "*"}).
     */
    private static List<String> namedTargets(List<String> targets) {
        if (targets == null || targets.stream().anyMatch(name -> name != null && "*".equals(name.strip()))) {
            return null;
        }
        List<String> names = new ArrayList<>();
        for (String name : targets) {
            if (name != null && !name.isBlank()) {
                names.add(name.strip());
            }
        }
        return names;
    }

    /**
     * The English subject of a role's sentences; the Manager localises the reserved
     * two.
     */
    private static String subjectOf(String role) {
        return switch (role) {
            case EmailSenderRoles.ROLE_DEFAULT -> "Other authenticated senders (role default)";
            case EmailSenderRoles.ROLE_ANONYMOUS -> "Unauthenticated senders (role anonymous)";
            default -> "Role " + role;
        };
    }

    private static String join(List<String> items) {
        if (items.isEmpty()) {
            return "nothing";
        }
        if (items.size() == 1) {
            return items.get(0);
        }
        return String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.get(items.size() - 1);
    }

    private static Statement statement(String code, Map<String, Object> params, String text) {
        return new Statement(code, new LinkedHashMap<>(params), text);
    }

    /**
     * {@code P14D} rather than {@code PT336H}: whole days as days, as the setting
     * is written.
     */
    private static String isoDuration(Duration duration) {
        return !duration.isZero() && duration.getNano() == 0 && duration.toSeconds() % 86_400 == 0
                ? "P" + duration.toDays() + "D"
                : duration.toString();
    }

    private static List<String> nonNull(List<String> list) {
        return list == null ? List.of() : list.stream().filter(item -> item != null && !item.isBlank()).toList();
    }
}
