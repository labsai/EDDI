/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.sendout;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.SendOutGrant;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.InMemoryEmailSuppressionStore;
import ai.labs.eddi.integrations.email.transport.MailTransport;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A send-out integration, its stores, a transport double and a mail turn
 * holding the grant.
 */
public class SendOutTestSupport {

    public static final String INTEGRATION = "0a0a0a0a0a0a0a0a0a0a0a0a";
    public static final String AGENT = "0b0b0b0b0b0b0b0b0b0b0b0b";
    static final String CONVERSATION = "0c0c0c0c0c0c0c0c0c0c0c0c";
    public static final String REQUESTER = "staff@company.com";
    public static final String JANE = "jane@customer.com";

    public final InMemoryEmailMessageLedger ledger = new InMemoryEmailMessageLedger();
    final InMemoryEmailSuppressionStore suppressions = new InMemoryEmailSuppressionStore();
    public final MailTransport transport = mock(MailTransport.class);
    final EmailIntegrationDirectory directory = mock(EmailIntegrationDirectory.class);
    final ChannelIntegrationConfiguration configuration = new ChannelIntegrationConfiguration();
    public final EmailSendOutService service;

    public SendOutTestSupport() {
        this(Clock.fixed(Instant.parse("2026-11-23T10:00:00Z"), ZoneOffset.UTC));
    }

    SendOutTestSupport(Clock clock) {
        this(clock, null);
    }

    /** With {@code store} as the service's ledger (null: {@link #ledger}). */
    SendOutTestSupport(Clock clock, IEmailMessageLedger store) {
        Map<String, String> pc = new HashMap<>();
        pc.put("mode", "conversation");
        pc.put("transport", "imap");
        pc.put("connection", "mailbox");
        pc.put("host", "imap.company.com");
        pc.put("smtpHost", "smtp.company.com");
        pc.put("address", "eddi@company.com");
        configuration.setName("Mail clerk");
        configuration.setChannelType("email");
        configuration.setPlatformConfig(pc);
        ChannelTarget clerk = new ChannelTarget();
        clerk.setName("clerk");
        clerk.setType(ChannelTarget.TargetType.AGENT);
        clerk.setTargetId(AGENT);
        clerk.setSendOutTarget(true);
        configuration.setTargets(List.of(clerk));
        configuration.setDefaultTargetName("clerk");
        sendOut(new EmailControl.SendOut(true, List.of("*@customer.com", "bob@company.com", "carol@company.com"), null, null, null, null, null,
                null), List.of("company.com"));
        when(directory.find(INTEGRATION)).thenReturn(Optional.of(new EmailIntegrationDirectory.EmailIntegration(INTEGRATION,
                configuration, EmailChannelSettings.from(configuration.getPlatformConfig()))));
        try {
            when(transport.send(anyString(), any(), any(), anyString()))
                    .thenReturn("250 OK");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        service = new EmailSendOutService(directory, store == null ? ledger : store, suppressions, transport, Duration.ofDays(30), clock);
    }

    public void sendOut(EmailControl.SendOut sendOut, List<String> internalDomains) {
        // staff (company.com) may send out; everyone else is the default role, which
        // never may.
        configuration.setEmailControl(new EmailControl(List.of(new EmailControl.SenderRole("staff", List.of("*@company.com"))),
                Map.of("staff", new EmailControl.RolePolicy(null, null, null, true, null)), sendOut, internalDomains));
    }

    static SendOutGrant.Grant grant() {
        return grant("run-1");
    }

    /** The grant of run {@code run} of the same inbound mail. */
    static SendOutGrant.Grant grant(String run) {
        return new SendOutGrant.Grant(INTEGRATION, REQUESTER, "row-1", AGENT, run);
    }

    public static String args(String recipient, String subject, String body) {
        try {
            Map<String, String> map = new HashMap<>();
            map.put("recipient", recipient);
            map.put("subject", subject);
            map.put("body", body);
            return new ObjectMapper().writeValueAsString(map);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A mail turn of {@code userId} whose step carries the grant (or not). */
    static IConversationMemory mailTurn(String userId, boolean withGrant) {
        return mailTurn(userId, withGrant ? "run-1" : null);
    }

    /** The same, with the grant of run {@code run}; none when null. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static IConversationMemory mailTurn(String userId, String run) {
        IConversationMemory memory = mock(IConversationMemory.class);
        IConversationMemory.IWritableConversationStep step = mock(IConversationMemory.IWritableConversationStep.class);
        when(memory.getUserId()).thenReturn(userId);
        when(memory.getAgentId()).thenReturn(AGENT);
        when(memory.getConversationId()).thenReturn(CONVERSATION);
        when(memory.getOrigin()).thenReturn(TurnOrigin.EMAIL);
        when(memory.getCurrentStep()).thenReturn(step);
        if (run != null) {
            Context grant = SendOutGrant.contextValue(INTEGRATION, REQUESTER, "row-1", AGENT, run);
            when(step.getData("context:" + SendOutGrant.CONTEXT_KEY)).thenReturn((Data) new Data<>("context:" + SendOutGrant.CONTEXT_KEY, grant));
        }
        return memory;
    }
}
