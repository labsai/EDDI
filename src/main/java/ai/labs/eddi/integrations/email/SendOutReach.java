/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.EmailSendOut;
import ai.labs.eddi.configs.channels.model.EmailSenderLists;
import ai.labs.eddi.engine.security.TurnToolCeiling;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Whether a save lets a sender have an agent send mail who could not before,
 * judged by what an inbound mail would meet at runtime: the sender lists, the
 * role the sender resolves to (first match), that role's targets and tools, and
 * the send-out target's {@code allowedSenders}. Comparing the configured lists
 * would miss that removing or moving an earlier role assigns its senders anew.
 * A sender a reviewer could let in counts as let in.
 */
final class SendOutReach {

    /**
     * A part of an address no entry can name: it stands for "any other" address of
     * a domain.
     */
    private static final String ANY_OTHER = "\u0000";

    private SendOutReach() {
    }

    static boolean widened(ChannelIntegrationConfiguration now, ChannelIntegrationConfiguration was) {
        EmailChannelSettings settings = EmailChannelSettings.from(now);
        EmailChannelSettings before = EmailChannelSettings.from(was);
        if (inputs(now, settings).equals(inputs(was, before))) {
            return false; // nothing that decides who may send was touched
        }
        Set<String> senders = new LinkedHashSet<>();
        addProbes(senders, now, settings);
        addProbes(senders, was, before);
        for (ChannelTarget target : sendOutTargets(now)) {
            for (String sender : senders) {
                if (maySend(now, settings, target.getTargetId(), sender) && !maySend(was, before, target.getTargetId(), sender)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Everything {@link #maySend} reads of a configuration. */
    private static List<Object> inputs(ChannelIntegrationConfiguration configuration, EmailChannelSettings settings) {
        EmailControl control = configuration.getEmailControl();
        return Arrays.asList(settings.senderAllowlist(), settings.senderBlocklist(), settings.reviewsNotAllowlisted(),
                control == null ? null : control.getSenderRoles(), control == null ? null : control.getRolePolicies(),
                sendOutTargets(configuration).stream().map(t -> Arrays.asList(t.getTargetId(), t.getName(), t.getAllowedSenders())).toList());
    }

    private static boolean maySend(ChannelIntegrationConfiguration configuration, EmailChannelSettings settings, String agentId,
                                   String sender) {
        // Where not-allowlisted mail is held for review, the allowlist is no gate: a
        // reviewer can release such a mail, and it runs under its sender's role.
        if (SenderPatterns.matchesAny(sender, settings.senderBlocklist()) || !settings.reviewsNotAllowlisted()
                && !settings.senderAllowlist().isEmpty() && !SenderPatterns.matchesAny(sender, settings.senderAllowlist())) {
            return false;
        }
        var role = EmailSenderRoleResolver.resolve(configuration.getEmailControl(), sender, true, 0);
        return role.sendOut() && TurnToolCeiling.permits(role.toolCeiling(), EmailSendOut.TOOL_NAME)
                && sendOutTargets(configuration).stream()
                        .anyMatch(target -> agentId.equals(target.getTargetId()) && role.allowsTarget(target)
                                && EmailInboundProcessor.mayReach(target, sender, true));
    }

    private static List<ChannelTarget> sendOutTargets(ChannelIntegrationConfiguration configuration) {
        if (configuration.getTargets() == null) {
            return List.of();
        }
        return configuration.getTargets().stream()
                .filter(t -> t != null && t.getType() == ChannelTarget.TargetType.AGENT && t.sendsOut() && t.getTargetId() != null)
                .toList();
    }

    /**
     * One sender for every set of addresses the entries can tell apart: each named
     * address, another address of each named domain, and an address of another
     * subdomain under each {@code *@*.domain}.
     */
    private static void addProbes(Set<String> senders, ChannelIntegrationConfiguration configuration, EmailChannelSettings settings) {
        List<String> entries = new ArrayList<>(settings.senderAllowlist());
        entries.addAll(settings.senderBlocklist());
        EmailControl control = configuration.getEmailControl();
        if (control != null && control.getSenderRoles() != null) {
            control.getSenderRoles().stream().filter(r -> r != null && r.senders() != null).forEach(r -> entries.addAll(r.senders()));
        }
        sendOutTargets(configuration).stream().filter(t -> t.getAllowedSenders() != null)
                .forEach(t -> entries.addAll(t.getAllowedSenders()));
        for (String entry : entries) {
            String normalised;
            try {
                normalised = EmailSenderLists.normalise(entry);
            } catch (IllegalArgumentException e) {
                continue; // matches nothing at runtime either
            }
            String domain = normalised.substring(normalised.lastIndexOf('@') + 1);
            if (domain.startsWith("*.")) {
                senders.add(ANY_OTHER + "@" + ANY_OTHER + domain.substring(1));
            } else {
                senders.add(ANY_OTHER + "@" + domain);
                if (!normalised.startsWith("*@")) {
                    senders.add(normalised);
                }
            }
        }
    }
}
