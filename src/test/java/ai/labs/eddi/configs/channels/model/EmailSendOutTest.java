/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.model;

import ai.labs.eddi.configs.channels.model.EmailControl.RolePolicy;
import ai.labs.eddi.configs.channels.model.EmailControl.SendOut;
import ai.labs.eddi.configs.channels.model.EmailControl.SenderRole;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("emailControl.sendOut and internalDomains (email plan v3 §10.2), and the roles that may use them")
class EmailSendOutTest {

    static ChannelTarget target(String name, ChannelTarget.TargetType type, boolean sendOut) {
        ChannelTarget target = new ChannelTarget();
        target.setName(name);
        target.setType(type);
        target.setTargetId("0a0a0a0a0a0a0a0a0a0a0a0a");
        if (sendOut) {
            target.setSendOutTarget(true);
        }
        return target;
    }

    static final List<ChannelTarget> TARGETS = List.of(target("clerk", ChannelTarget.TargetType.AGENT, true),
            target("support", ChannelTarget.TargetType.AGENT, false));

    static List<String> errors(SendOut sendOut, List<String> domains, List<ChannelTarget> targets, boolean conversation) {
        List<String> errors = new ArrayList<>();
        EmailSendOut.validate(new EmailControl(null, null, sendOut, domains), targets, conversation, errors);
        return errors;
    }

    static SendOut enabled(List<String> recipients) {
        return new SendOut(true, recipients, null, null, null, null, null, null);
    }

    @Test
    @DisplayName("enabled needs outboundRecipients, conversation mode and a send-out target")
    void enabledNeedsRecipientsModeAndTarget() {
        assertTrue(String.join(" ", errors(enabled(List.of()), null, TARGETS, true)).contains("outboundRecipients is required"));
        assertTrue(String.join(" ", errors(enabled(List.of("*@customer.com")), null, TARGETS, false)).contains("conversation mode"));
        assertTrue(String.join(" ", errors(enabled(List.of("*@customer.com")), null, List.of(target("support", ChannelTarget.TargetType.AGENT,
                false)), true)).contains("sendOutTarget"));
        assertTrue(errors(enabled(List.of("*@customer.com", "jane@partner.com")), List.of("company.com"), TARGETS, true).isEmpty());
    }

    @Test
    @DisplayName("approveExternal is fixed at every; approveInternal, maxPerDay and replyWindow are checked")
    void fixedAndBoundedValues() {
        assertFalse(errors(new SendOut(true, List.of("*@c.com"), "new", null, null, null, null, null), null, TARGETS, true).isEmpty());
        assertTrue(errors(new SendOut(true, List.of("*@c.com"), "every", null, null, null, null, null), null, TARGETS, true).isEmpty());
        assertFalse(errors(new SendOut(true, List.of("*@c.com"), null, "sometimes", null, null, null, null), null, TARGETS, true).isEmpty());
        assertFalse(errors(new SendOut(true, List.of("*@c.com"), null, null, 0, null, null, null), null, TARGETS, true).isEmpty());
        assertFalse(errors(new SendOut(true, List.of("*@c.com"), null, null, 501, null, null, null), null, TARGETS, true).isEmpty());
        assertFalse(errors(new SendOut(true, List.of("*@c.com"), null, null, null, null, null, "P91D"), null, TARGETS, true).isEmpty());
        assertFalse(errors(new SendOut(true, List.of("*@c.com"), null, null, null, null, null, "two weeks"), null, TARGETS, true).isEmpty());
    }

    @Test
    @DisplayName("recipient patterns are those of the sender lists: *@* and lists are refused, the rest normalised")
    void recipientPatterns() {
        assertFalse(errors(enabled(List.of("*@*")), null, TARGETS, true).isEmpty());
        assertFalse(errors(enabled(List.of("a@b.com, c@d.com")), null, TARGETS, true).isEmpty());
        List<String> errors = new ArrayList<>();
        EmailControl normalised = EmailSendOut.validate(new EmailControl(null, null, enabled(List.of("Jane@Customer.COM", "jane@customer.com")),
                null), TARGETS, true, errors);
        assertEquals(List.of("jane@customer.com"), normalised.getSendOut().outboundRecipients());
    }

    @Test
    @DisplayName("internalDomains: domains or *.domains; an address counts as internal only below one")
    void internalDomains() {
        assertFalse(errors(null, List.of("not a domain"), TARGETS, true).isEmpty());
        assertTrue(errors(null, List.of("company.com", "*.company.de"), TARGETS, true).isEmpty());
        assertTrue(EmailSendOut.isInternal(List.of("company.com"), "bob@company.com"));
        assertFalse(EmailSendOut.isInternal(List.of("company.com"), "bob@company.com.evil.example"));
        assertTrue(EmailSendOut.isInternal(List.of("*.company.de"), "bob@mail.company.de"));
        assertFalse(EmailSendOut.isInternal(List.of(), "bob@company.com"), "no internal domain: everything is external");
    }

    @Test
    @DisplayName("the audit diff names fields and counts, never a recipient")
    void diffWithoutAddresses() {
        EmailControl before = new EmailControl(null, null, enabled(List.of("jane@customer.com")), null);
        EmailControl after = new EmailControl(null, null, new SendOut(true, List.of("joe@customer.com", "*@partner.com"), null, "every", null,
                null, null, null), List.of("company.com"));

        List<String> changes = EmailSendOut.diff(before, after);

        assertEquals(List.of("outboundRecipients+2", "outboundRecipients-1", "sendOut.approveInternal", "internalDomains"), changes);
        assertFalse(changes.toString().contains("@"));
    }

    @Test
    @DisplayName("an edit of the roles keeps the send-out settings, and the other way round")
    void rolesAndSendOutAreIndependent() {
        EmailControl control = new EmailControl(List.of(new SenderRole("staff", List.of("*@company.com"))),
                Map.of("staff", new RolePolicy(null, null, null, true, null)), enabled(List.of("*@customer.com")), List.of("company.com"));

        EmailControl rolesOnly = EmailSenderRoles.validate(control, TARGETS, 0);
        EmailControl merged = control.withRolesOf(rolesOnly);

        assertEquals(control.getSendOut(), merged.getSendOut());
        assertEquals(List.of("company.com"), merged.getInternalDomains());
        assertEquals(1, merged.getSenderRoles().size());
        assertFalse(new EmailControl(null, null, enabled(List.of("*@c.com")), null).isActive(), "send-out alone activates no roles");
    }

    @Test
    @DisplayName("roles: sendOut true is accepted, but never for anonymous")
    void roleSendOut() {
        var staff = new EmailControl(List.of(new SenderRole("staff", List.of("*@company.com"))),
                Map.of("staff", new RolePolicy(null, null, null, true, null)));
        assertTrue(EmailSenderRoles.validate(staff, TARGETS, 0).getRolePolicies().get("staff").sendOut());

        var anonymous = new EmailControl(null, Map.of("anonymous", new RolePolicy(null, null, null, true, null)));
        assertThrows(IllegalArgumentException.class, () -> EmailSenderRoles.validate(anonymous, TARGETS, 0));
    }

    @Test
    @DisplayName("roles: the default role can never be given sendOut")
    void defaultRoleNoSendOut() {
        var control = new EmailControl(List.of(new SenderRole("staff", List.of("*@company.com"))),
                Map.of("staff", new RolePolicy(null, null, null, null, null), "default", new RolePolicy(null, null, null, true, null)));

        var refused = assertThrows(IllegalArgumentException.class, () -> EmailSenderRoles.validate(control, TARGETS, 0));
        assertTrue(refused.getMessage().contains("default role"), refused.getMessage());
    }

    @Test
    @DisplayName("a merge patch keeps every field it leaves out; an explicit [] clears the recipients")
    void mergePatch() {
        var stored = new SendOut(true, List.of("jane@c.com"), "every", "never", 5, false, false, "P3D");

        assertEquals(stored, EmailSendOut.merge(stored, null));
        assertEquals(stored, EmailSendOut.merge(stored, new SendOut(null, null, null, null, null, null, null, null)), "{} changes nothing");
        var merged = EmailSendOut.merge(stored, new SendOut(null, List.of("*@d.com"), null, null, null, null, null, null));
        assertEquals(List.of("*@d.com"), merged.outboundRecipients());
        assertEquals("never", merged.approveInternal(), "not back to the default 'new'");
        assertEquals(5, merged.maxPerDay(), "not back to 20");
        assertEquals(false, merged.allowReplies(), "not back to true");
        assertEquals(List.of(), EmailSendOut.merge(stored, new SendOut(null, List.of(), null, null, null, null, null, null)).outboundRecipients());
    }

    @Test
    @DisplayName("roles: an approvalPolicy is accepted, normalised, and refused where it would reach a group")
    void roleApprovalPolicy() {
        var staff = new EmailControl(List.of(new SenderRole("staff", List.of("*@company.com"))),
                Map.of("staff", new RolePolicy(null, null, "EVERY_TURN", null, null)));
        assertEquals("everyTurn", EmailSenderRoles.validate(staff, TARGETS, 0).getRolePolicies().get("staff").approvalPolicy());

        var unknown = new EmailControl(List.of(new SenderRole("staff", List.of("*@company.com"))),
                Map.of("staff", new RolePolicy(null, null, "sometimes", null, null)));
        assertThrows(IllegalArgumentException.class, () -> EmailSenderRoles.validate(unknown, TARGETS, 0));

        List<ChannelTarget> withGroup = List.of(target("clerk", ChannelTarget.TargetType.AGENT, true),
                target("panel", ChannelTarget.TargetType.GROUP, false));
        assertThrows(IllegalArgumentException.class, () -> EmailSenderRoles.validate(staff, withGroup, 0), "'*' reaches the group");
        var narrowed = new EmailControl(List.of(new SenderRole("staff", List.of("*@company.com"))),
                Map.of("staff", new RolePolicy(List.of("clerk"), null, "actions", null, null)));
        assertEquals("actions", EmailSenderRoles.validate(narrowed, withGroup, 0).getRolePolicies().get("staff").approvalPolicy());
    }
}
