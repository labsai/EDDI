/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import ai.labs.eddi.configs.channels.model.EmailControl.SendOut;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Send-out to third parties (email plan v3 §10): the settings in
 * {@code emailControl.sendOut} and {@code emailControl.internalDomains}, their
 * validation, and the targeted edit {@code GET}/{@code PUT .../email-send-out}
 * with the MCP tools {@code list_email_send_out} /
 * {@code update_email_send_out}.
 * <p>
 * The amendment of v2 §2.3 this implements (v3 §2.2): the model never sends to
 * an address outside {@code outboundRecipients} — refused in code before an
 * approval is asked for; a send outside {@code internalDomains} is approved by
 * a person every time, bound to the exact recipient, subject and body; and only
 * a sender whose role allows send-out can cause one.
 */
public final class EmailSendOut {

    /** The tool a send-out target's agent gets. */
    public static final String TOOL_NAME = "sendMail";

    public static final String APPROVE_EVERY = "every";
    public static final String APPROVE_NEW = "new";
    public static final String APPROVE_NEVER = "never";
    private static final Set<String> APPROVE_INTERNAL_VALUES = Set.of(APPROVE_EVERY, APPROVE_NEW, APPROVE_NEVER);

    /** Most {@code outboundRecipients} patterns. */
    public static final int MAX_OUTBOUND_RECIPIENTS = 500;
    public static final int DEFAULT_MAX_PER_DAY = 20;
    public static final int MAX_MAX_PER_DAY = 500;
    public static final Duration DEFAULT_REPLY_WINDOW = Duration.ofDays(14);
    public static final Duration MAX_REPLY_WINDOW = Duration.ofDays(90);

    /** Most {@code emailControl.internalDomains} entries. */
    public static final int MAX_INTERNAL_DOMAINS = 100;

    /** {@code example.com} or {@code *.example.com}: labels of a host name. */
    private static final Pattern INTERNAL_DOMAIN = Pattern
            .compile("^(\\*\\.)?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");

    private EmailSendOut() {
    }

    /** The send-out settings of one version of an integration. */
    public record View(Integer version, SendOut sendOut, List<String> internalDomains) {
    }

    /** The body of {@code PUT .../email-send-out}: replaces both as a whole. */
    public record UpdateRequest(Integer expectedVersion, SendOut sendOut, List<String> internalDomains, String reason) {
    }

    /** The answer to an edit. */
    public record UpdateResult(Integer previousVersion, Integer version, boolean changed, SendOut sendOut, List<String> internalDomains,
            List<String> changes, List<String> warnings) {
    }

    /**
     * The settings with their defaults applied — what the runtime reads. A control
     * without {@code sendOut} is {@link #OFF}.
     */
    public record Effective(boolean enabled, List<String> outboundRecipients, String approveInternal, int maxPerDay, boolean copyRequester,
            boolean allowReplies, Duration replyWindow, List<String> internalDomains) {
    }

    /** Send-out switched off. */
    public static final Effective OFF = new Effective(false, List.of(), APPROVE_NEW, DEFAULT_MAX_PER_DAY, true, false, DEFAULT_REPLY_WINDOW,
            List.of());

    /**
     * The effective settings of {@code control}. Never throws: an unreadable value
     * is the strict one.
     */
    public static Effective of(EmailControl control) {
        SendOut sendOut = control == null ? null : control.getSendOut();
        if (sendOut == null) {
            return OFF;
        }
        List<String> recipients = sendOut.outboundRecipients() == null ? List.of() : List.copyOf(sendOut.outboundRecipients());
        boolean enabled = Boolean.TRUE.equals(sendOut.enabled()) && !recipients.isEmpty();
        String internal = sendOut.approveInternal() == null ? APPROVE_NEW : sendOut.approveInternal().trim().toLowerCase(Locale.ROOT);
        if (!APPROVE_INTERNAL_VALUES.contains(internal)) {
            internal = APPROVE_EVERY;
        }
        int maxPerDay = sendOut.maxPerDay() == null || sendOut.maxPerDay() <= 0
                ? DEFAULT_MAX_PER_DAY
                : Math.min(sendOut.maxPerDay(), MAX_MAX_PER_DAY);
        Duration window;
        try {
            window = sendOut.replyWindow() == null ? DEFAULT_REPLY_WINDOW : Duration.parse(sendOut.replyWindow().trim());
            if (window.isNegative() || window.isZero() || window.compareTo(MAX_REPLY_WINDOW) > 0) {
                window = DEFAULT_REPLY_WINDOW;
            }
        } catch (DateTimeParseException e) {
            window = DEFAULT_REPLY_WINDOW;
        }
        return new Effective(enabled, recipients, internal, maxPerDay, !Boolean.FALSE.equals(sendOut.copyRequester()),
                !Boolean.FALSE.equals(sendOut.allowReplies()), window, internalDomains(control));
    }

    /**
     * {@code emailControl.internalDomains}, normalised (lower case, blanks
     * dropped).
     */
    public static List<String> internalDomains(EmailControl control) {
        List<String> domains = new ArrayList<>();
        if (control != null && control.getInternalDomains() != null) {
            for (String entry : control.getInternalDomains()) {
                if (entry != null && !entry.isBlank()) {
                    domains.add(entry.strip().toLowerCase(Locale.ROOT));
                }
            }
        }
        return domains;
    }

    /**
     * Whether {@code address} is internal: its domain is one of {@code domains}, or
     * below a {@code *.domain} entry. Null, an address without a domain and every
     * address when no internal domain is configured are external.
     */
    public static boolean isInternal(List<String> domains, String address) {
        if (address == null || domains == null) {
            return false;
        }
        int at = address.lastIndexOf('@');
        if (at < 0 || at == address.length() - 1) {
            return false;
        }
        String domain = address.substring(at + 1).strip().toLowerCase(Locale.ROOT);
        for (String pattern : domains) {
            if (pattern.startsWith("*.")) {
                if (domain.endsWith(pattern.substring(1))) {
                    return true;
                }
            } else if (domain.equals(pattern)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks and normalises the send-out part of {@code control} — {@code sendOut}
     * and {@code internalDomains} — against the integration. Problems go to
     * {@code errors}, each fit for a {@code 400}.
     *
     * @param conversationMode
     *            whether the integration replies (conversation mode); send-out
     *            needs its reply path, which belongs to that mode in this version
     * @return {@code control} with the two normalised, or unchanged when it has
     *         neither
     */
    public static EmailControl validate(EmailControl control, List<ChannelTarget> targets, boolean conversationMode, List<String> errors) {
        if (control == null) {
            return null;
        }
        List<String> domains = control.getInternalDomains();
        List<String> normalisedDomains = null;
        if (domains != null) {
            if (domains.size() > MAX_INTERNAL_DOMAINS) {
                errors.add("emailControl.internalDomains holds at most " + MAX_INTERNAL_DOMAINS + " entries.");
            }
            Set<String> kept = new LinkedHashSet<>();
            for (int i = 0; i < domains.size(); i++) {
                String entry = domains.get(i);
                if (entry == null || !INTERNAL_DOMAIN.matcher(entry.strip().toLowerCase(Locale.ROOT)).matches()) {
                    errors.add("emailControl.internalDomains entry " + (i + 1) + " must be a domain ('example.com') or '*.example.com'.");
                } else {
                    kept.add(entry.strip().toLowerCase(Locale.ROOT));
                }
            }
            normalisedDomains = kept.isEmpty() ? null : List.copyOf(kept);
        }

        SendOut sendOut = control.getSendOut();
        SendOut normalised = null;
        if (sendOut != null) {
            normalised = validateSendOut(sendOut, targets, conversationMode, errors);
        }
        return control.withSendOut(normalised, normalisedDomains);
    }

    private static SendOut validateSendOut(SendOut sendOut, List<ChannelTarget> targets, boolean conversationMode, List<String> errors) {
        boolean enabled = Boolean.TRUE.equals(sendOut.enabled());
        List<String> recipients = null;
        if (sendOut.outboundRecipients() != null) {
            if (sendOut.outboundRecipients().size() > MAX_OUTBOUND_RECIPIENTS) {
                errors.add("emailControl.sendOut.outboundRecipients holds at most " + MAX_OUTBOUND_RECIPIENTS + " entries.");
            }
            Set<String> kept = new LinkedHashSet<>();
            for (String entry : sendOut.outboundRecipients()) {
                try {
                    kept.add(EmailSenderLists.normalise(entry));
                } catch (IllegalArgumentException e) {
                    errors.add("emailControl.sendOut.outboundRecipients: '" + clip(entry) + "' must be 'user@domain', '*@domain' or "
                            + "'*@*.domain'.");
                }
            }
            recipients = List.copyOf(kept);
        }
        if (enabled && (recipients == null || recipients.isEmpty())) {
            errors.add("emailControl.sendOut.outboundRecipients is required when send-out is enabled: list the addresses (or "
                    + "*@domain patterns) a send-out agent may mail. Nothing outside it is ever sent to.");
        }
        String external = sendOut.approveExternal() == null ? null : sendOut.approveExternal().trim().toLowerCase(Locale.ROOT);
        if (external != null && !APPROVE_EVERY.equals(external)) {
            errors.add("emailControl.sendOut.approveExternal is fixed at 'every': each send to an address outside internalDomains is "
                    + "approved by a person.");
        }
        String internal = sendOut.approveInternal() == null ? null : sendOut.approveInternal().trim().toLowerCase(Locale.ROOT);
        if (internal != null && !APPROVE_INTERNAL_VALUES.contains(internal)) {
            errors.add("emailControl.sendOut.approveInternal must be 'every', 'new' or 'never'.");
        }
        Integer maxPerDay = sendOut.maxPerDay();
        if (maxPerDay != null && (maxPerDay < 1 || maxPerDay > MAX_MAX_PER_DAY)) {
            errors.add("emailControl.sendOut.maxPerDay must be between 1 and " + MAX_MAX_PER_DAY + ".");
        }
        String window = sendOut.replyWindow() == null ? null : sendOut.replyWindow().trim();
        if (window != null) {
            try {
                Duration parsed = Duration.parse(window);
                if (parsed.isNegative() || parsed.isZero() || parsed.compareTo(MAX_REPLY_WINDOW) > 0) {
                    errors.add("emailControl.sendOut.replyWindow must be a positive ISO-8601 duration of at most P90D.");
                }
            } catch (DateTimeParseException e) {
                errors.add("emailControl.sendOut.replyWindow must be an ISO-8601 duration such as P14D.");
            }
        }
        if (enabled) {
            if (!conversationMode) {
                errors.add("emailControl.sendOut needs email conversation mode in this version: the mail leaves through the "
                        + "integration's own reply path (its SMTP relay, or Graph), which only that mode has.");
            }
            boolean anyTarget = targets != null && targets.stream().anyMatch(t -> t != null && t.sendsOut());
            if (!anyTarget) {
                errors.add("emailControl.sendOut is enabled, but no target is a send-out target: set sendOutTarget: true on the AGENT "
                        + "target whose agent sends the mail.");
            }
        }
        return new SendOut(sendOut.enabled(), recipients, external, internal, maxPerDay, sendOut.copyRequester(), sendOut.allowReplies(),
                window);
    }

    /**
     * {@code patch} applied to {@code stored} as a JSON merge patch: every field
     * the patch leaves out ({@code null}) keeps the stored value; an explicit empty
     * list clears {@code outboundRecipients}. A {@code null} patch changes nothing.
     */
    public static SendOut merge(SendOut stored, SendOut patch) {
        if (patch == null) {
            return stored;
        }
        if (stored == null) {
            return patch;
        }
        return new SendOut(pick(patch.enabled(), stored.enabled()), pick(patch.outboundRecipients(), stored.outboundRecipients()),
                pick(patch.approveExternal(), stored.approveExternal()), pick(patch.approveInternal(), stored.approveInternal()),
                pick(patch.maxPerDay(), stored.maxPerDay()), pick(patch.copyRequester(), stored.copyRequester()),
                pick(patch.allowReplies(), stored.allowReplies()), pick(patch.replyWindow(), stored.replyWindow()));
    }

    private static <T> T pick(T patch, T stored) {
        return patch != null ? patch : stored;
    }

    /**
     * What changed between two controls' send-out settings, for the audit entry:
     * field names and how many recipient patterns were added or removed — never a
     * pattern, which can be an address.
     */
    public static List<String> diff(EmailControl before, EmailControl after) {
        List<String> changes = new ArrayList<>();
        SendOut a = before == null ? null : before.getSendOut();
        SendOut b = after == null ? null : after.getSendOut();
        if (a == null && b != null) {
            changes.add("sendOut+");
        } else if (a != null && b == null) {
            changes.add("sendOut-");
        }
        if (a != null || b != null) {
            List<String> ra = a == null || a.outboundRecipients() == null ? List.of() : a.outboundRecipients();
            List<String> rb = b == null || b.outboundRecipients() == null ? List.of() : b.outboundRecipients();
            long added = rb.stream().filter(r -> !ra.contains(r)).count();
            long removed = ra.stream().filter(r -> !rb.contains(r)).count();
            if (added > 0) {
                changes.add("outboundRecipients+" + added);
            }
            if (removed > 0) {
                changes.add("outboundRecipients-" + removed);
            }
            Map<String, Object[]> fields = Map.of("enabled", new Object[]{field(a, SendOut::enabled), field(b, SendOut::enabled)},
                    "approveInternal", new Object[]{field(a, SendOut::approveInternal), field(b, SendOut::approveInternal)},
                    "maxPerDay", new Object[]{field(a, SendOut::maxPerDay), field(b, SendOut::maxPerDay)},
                    "copyRequester", new Object[]{field(a, SendOut::copyRequester), field(b, SendOut::copyRequester)},
                    "allowReplies", new Object[]{field(a, SendOut::allowReplies), field(b, SendOut::allowReplies)},
                    "replyWindow", new Object[]{field(a, SendOut::replyWindow), field(b, SendOut::replyWindow)});
            for (String name : List.of("enabled", "approveInternal", "maxPerDay", "copyRequester", "allowReplies", "replyWindow")) {
                Object[] pair = fields.get(name);
                if (!Objects.equals(pair[0], pair[1])) {
                    changes.add("sendOut." + name);
                }
            }
        }
        if (!Objects.equals(internalDomains(before), internalDomains(after))) {
            changes.add("internalDomains");
        }
        return changes;
    }

    private static Object field(SendOut sendOut, Function<SendOut, Object> getter) {
        return sendOut == null ? null : getter.apply(sendOut);
    }

    private static String clip(String value) {
        if (value == null) {
            return "null";
        }
        String stripped = value.strip();
        return stripped.length() > 80 ? stripped.substring(0, 80) + "…" : stripped;
    }
}
