/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.EmailControl.RolePolicy;
import ai.labs.eddi.configs.channels.model.EmailControl.SenderRole;
import ai.labs.eddi.configs.channels.model.EmailSenderRoles;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Which role a mail's sender has, and what that role leaves of the
 * integration's limits (email plan v3 §9). Pure: called once per mail by
 * {@link EmailInboundProcessor}, after authentication, the sender lists and
 * replay protection, with the sender of the <b>signed view</b>.
 * <p>
 * Everything is computed as a narrowing of what already applies, so a stored
 * policy that widens (a cap above the integration's, a target it does not have)
 * widens nothing:
 * <ul>
 * <li>an unauthenticated mail is {@link EmailSenderRoles#ROLE_ANONYMOUS} before
 * any pattern is looked at — a bare {@code From} never earns a role;</li>
 * <li>a target must pass the target's own rules ({@code allowedSenders}) and
 * the role's {@code targets};</li>
 * <li>the per-sender cap is the lower of the integration's and the role's;</li>
 * <li>the tool ceiling only removes tools.</li>
 * </ul>
 */
public final class EmailSenderRoleResolver {

    private EmailSenderRoleResolver() {
    }

    /**
     * The role a mail runs under.
     *
     * @param role
     *            the role's name, for {@code mail.senderRole}; prompts only, never
     *            read back for enforcement
     * @param targets
     *            target names (lower case) the role may reach; {@code null} for
     *            every target
     * @param toolCeiling
     *            the only tool names a turn may call; {@code null} for no
     *            restriction, empty for none at all
     * @param maxTurnsPerSenderPerDay
     *            the effective cap, {@code 0} for none
     * @param refusal
     *            non-null when the mail must be refused outright (a role without a
     *            policy: fail closed)
     * @param approvalPolicy
     *            the email approval gate the role asks for at least; the stricter
     *            of this and the target's own applies ({@link #effectivePolicy})
     * @param sendOut
     *            whether a mail of this role may have a send-out target mail a
     *            third party (email plan v3 §10); never for {@code anonymous}
     */
    public record Resolved(String role, Set<String> targets, Set<String> toolCeiling, int maxTurnsPerSenderPerDay, String refusal,
            ChannelTarget.ApprovalPolicy approvalPolicy, boolean sendOut) {

        public Resolved {
            approvalPolicy = approvalPolicy == null ? ChannelTarget.ApprovalPolicy.NONE : approvalPolicy;
        }

        /** A role that asks for no approval of its own and never sends out. */
        public Resolved(String role, Set<String> targets, Set<String> toolCeiling, int maxTurnsPerSenderPerDay, String refusal) {
            this(role, targets, toolCeiling, maxTurnsPerSenderPerDay, refusal, ChannelTarget.ApprovalPolicy.NONE, false);
        }

        /**
         * The approval policy a mail for {@code target} runs under: the stricter of the
         * target's and the role's - a role can only narrow. A GROUP target has none
         * (refused at save for a role that asks for one, and a group turn cannot wait).
         */
        public ChannelTarget.ApprovalPolicy effectivePolicy(ChannelTarget target) {
            if (target == null || target.getType() == ChannelTarget.TargetType.GROUP) {
                return ChannelTarget.ApprovalPolicy.NONE;
            }
            ChannelTarget.ApprovalPolicy own = target.effectiveApprovalPolicy();
            return approvalPolicy.ordinal() > own.ordinal() ? approvalPolicy : own;
        }

        /** Whether the role lets the mail reach {@code target}. */
        public boolean allowsTarget(ChannelTarget target) {
            if (target == null) {
                return false;
            }
            // A group runs its members' own tools; a tool ceiling cannot follow it there.
            if (toolCeiling != null && target.getType() == ChannelTarget.TargetType.GROUP) {
                return false;
            }
            return targets == null || (target.getName() != null && targets.contains(target.getName().trim().toLowerCase(Locale.ROOT)));
        }

        /** Whether roles restrict anything for this mail. */
        public boolean restricts() {
            return targets != null || toolCeiling != null;
        }
    }

    /**
     * Resolves the role of a mail.
     *
     * @param control
     *            the integration's {@code emailControl}, or {@code null}
     * @param sender
     *            the normalised sender of the signed view
     * @param authenticated
     *            whether the mail has an aligned DKIM pass
     * @param integrationCap
     *            the integration's {@code maxTurnsPerSenderPerDay}, {@code 0} for
     *            none
     */
    public static Resolved resolve(EmailControl control, String sender, boolean authenticated, int integrationCap) {
        if (control == null || !control.isActive()) {
            // No roles configured: today's behaviour, exactly.
            return new Resolved(EmailSenderRoles.ROLE_DEFAULT, null, null, integrationCap, null);
        }
        Map<String, RolePolicy> policies = control.getRolePolicies() == null ? Map.of() : control.getRolePolicies();
        if (!authenticated) {
            RolePolicy policy = policies.get(EmailSenderRoles.ROLE_ANONYMOUS);
            // An unauthenticated sender never gets a tool, whatever is stored.
            return narrowed(EmailSenderRoles.ROLE_ANONYMOUS, policy, Set.of(), integrationCap);
        }
        String role = EmailSenderRoles.ROLE_DEFAULT;
        for (SenderRole entry : control.hasRoles() ? control.getSenderRoles() : List.<SenderRole>of()) {
            if (entry != null && entry.role() != null && entry.senders() != null && sender != null
                    && SenderPatterns.matchesAny(sender, entry.senders())) {
                role = entry.role();
                break;
            }
        }
        RolePolicy policy = policies.get(role);
        if (policy == null && !EmailSenderRoles.RESERVED_ROLES.contains(role)) {
            return new Resolved(role, Set.of(), Set.of(), integrationCap, "blocked:role_without_policy");
        }
        return narrowed(role, policy, policy == null ? null : ceiling(policy.tools()), integrationCap);
    }

    /**
     * What {@code role} leaves when the mail does not show that it was meant for
     * this integration: nothing beyond what any other authenticated sender has. The
     * restrictions of the role and of the default role both apply, and send-out
     * never does. A role that grants nothing extra comes back unchanged.
     */
    public static Resolved withoutExtraRights(EmailControl control, Resolved role, int integrationCap) {
        if (control == null || !control.isActive() || role.refusal() != null || EmailSenderRoles.RESERVED_ROLES.contains(role.role())) {
            return role;
        }
        RolePolicy policy = control.getRolePolicies() == null ? null : control.getRolePolicies().get(EmailSenderRoles.ROLE_DEFAULT);
        Resolved base = narrowed(EmailSenderRoles.ROLE_DEFAULT, policy, policy == null ? null : ceiling(policy.tools()), integrationCap);
        Set<String> targets = both(role.targets(), base.targets());
        Set<String> tools = both(role.toolCeiling(), base.toolCeiling());
        int cap = cap(role.maxTurnsPerSenderPerDay(), base.maxTurnsPerSenderPerDay());
        ChannelTarget.ApprovalPolicy approval = role.approvalPolicy().ordinal() > base.approvalPolicy().ordinal()
                ? role.approvalPolicy()
                : base.approvalPolicy();
        if (Objects.equals(targets, role.targets()) && Objects.equals(tools, role.toolCeiling()) && cap == role.maxTurnsPerSenderPerDay()
                && approval == role.approvalPolicy() && !role.sendOut()) {
            return role;
        }
        return new Resolved(EmailSenderRoles.ROLE_DEFAULT, targets, tools, cap, null, approval, false);
    }

    /** The names both sets allow, where {@code null} allows every one. */
    private static Set<String> both(Set<String> one, Set<String> other) {
        if (one == null || other == null) {
            return one == null ? other : one;
        }
        Set<String> out = new LinkedHashSet<>(one);
        out.retainAll(other);
        return Set.copyOf(out);
    }

    private static Resolved narrowed(String role, RolePolicy policy, Set<String> toolCeiling, int integrationCap) {
        Set<String> targets = policy == null ? null : targets(policy.targets());
        int cap = cap(integrationCap, policy == null ? null : policy.maxTurnsPerSenderPerDay());
        // Never send-out for an unauthenticated mail, nor for the default role,
        // whatever is stored (email plan v3 §9.1).
        boolean sendOut = policy != null && Boolean.TRUE.equals(policy.sendOut()) && !EmailSenderRoles.RESERVED_ROLES.contains(role);
        return new Resolved(role, targets, toolCeiling, cap, null, approvalPolicy(policy), sendOut);
    }

    /**
     * The role's approval policy; one that cannot be read is the strictest - a
     * stored document that slipped past validation must not open the gate.
     */
    static ChannelTarget.ApprovalPolicy approvalPolicy(RolePolicy policy) {
        if (policy == null || policy.approvalPolicy() == null) {
            return ChannelTarget.ApprovalPolicy.NONE;
        }
        try {
            return ChannelTarget.ApprovalPolicy.parse(policy.approvalPolicy());
        } catch (IllegalArgumentException e) {
            return ChannelTarget.ApprovalPolicy.EVERY_TURN;
        }
    }

    /** The lower of two caps, where {@code 0} (or absent) means none. */
    static int cap(int integrationCap, Integer roleCap) {
        if (roleCap == null || roleCap <= 0) {
            return integrationCap;
        }
        return integrationCap <= 0 ? roleCap : Math.min(integrationCap, roleCap);
    }

    private static Set<String> targets(List<String> names) {
        if (names == null || names.contains(EmailSenderRoles.ALL_TARGETS)) {
            return null;
        }
        Set<String> out = new LinkedHashSet<>();
        for (String name : names) {
            if (name != null) {
                out.add(name.trim().toLowerCase(Locale.ROOT));
            }
        }
        return Set.copyOf(out);
    }

    private static Set<String> ceiling(List<String> tools) {
        if (tools == null) {
            return null;
        }
        Set<String> out = new LinkedHashSet<>();
        for (String tool : tools) {
            if (tool != null && !tool.isBlank()) {
                out.add(tool.trim());
            }
        }
        return Set.copyOf(out);
    }
}
