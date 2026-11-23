/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.sendout;

import ai.labs.eddi.configs.channels.model.EmailSendOut;
import ai.labs.eddi.engine.security.SendOutGrant;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import ai.labs.eddi.modules.llm.tools.spi.ToolContribution;
import ai.labs.eddi.modules.llm.tools.spi.ToolSourceProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * Contributes {@code sendMail} (email plan v3 §10) to exactly one kind of turn:
 * a mail turn whose step carries the email channel's send-out grant
 * ({@link SendOutGrant}) — a mail from a sender whose role allows send-out, to
 * a send-out target, of an integration with send-out enabled. Every other turn,
 * and every turn of a send-out recipient's or an unauthenticated sender's
 * conversation, gets nothing: the tool is not assembled, so the model never
 * sees it.
 */
@ApplicationScoped
public class SendMailToolsProvider implements ToolSourceProvider {

    /**
     * The source tag {@code toolApprovals} patterns address it by
     * ({@code email:sendMail}).
     */
    public static final String SOURCE = "email";

    private final EmailSendOutService service;

    @Inject
    public SendMailToolsProvider(EmailSendOutService service) {
        this.service = service;
    }

    @Override
    public String source() {
        return SOURCE;
    }

    @Override
    public ToolContribution contribute(ToolAssemblyContext ctx) {
        if (ctx == null || ctx.memory() == null) {
            return ToolContribution.empty();
        }
        SendOutGrant.Grant grant = SendOutGrant.of(ctx.memory());
        // The grant names the send-out target's agent: no other agent's turn gets the
        // tool, even if the grant reached its step.
        if (grant == null || ctx.memory().getAgentId() == null || !ctx.memory().getAgentId().equals(grant.agentId())) {
            return ToolContribution.empty();
        }
        SendMailTool tool = new SendMailTool(service, ctx.memory());
        String name = EmailSendOut.TOOL_NAME;
        return new ToolContribution(List.of(SendMailTool.specification()), Map.of(name, tool), Map.of(name, SOURCE), Map.of(), List.of(),
                Map.of(), Map.of(name, tool.resolver()));
    }
}
