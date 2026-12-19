/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.integrations.email.EmailTargetRouting.RouteDecision;
import ai.labs.eddi.integrations.email.EmailTargetRouting.Source;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EmailConsultsTest {

    private static ChannelTarget target(String name, String agentId) {
        var target = new ChannelTarget();
        target.setName(name);
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId(agentId);
        return target;
    }

    @Test
    @DisplayName("a target the role may not reach does not take the slot of another target of the same agent")
    void disallowedFirstTargetDoesNotShadowAPermittedOne() {
        var intake = target("intake", "agent-intake");
        intake.setConsultable(List.of("legal", "legal-eu"));
        var legal = target("legal", "agent-legal");
        var legalEu = target("legal-eu", "agent-legal");
        var integration = new ChannelIntegrationConfiguration();
        integration.setTargets(List.of(intake, legal, legalEu));
        var route = new RouteDecision(intake, Source.MENTION, List.of("legal", "legal-eu"));

        assertEquals(List.of(legal), EmailConsults.requested(integration, "agent-intake", route, "alice@x.com", true),
                "without a role filter the first target of an agent wins");
        assertEquals(List.of(legalEu),
                EmailConsults.requested(integration, "agent-intake", route, "alice@x.com", true, t -> !"legal".equals(t.getName())),
                "the role forbids the first target: the second one of the same agent is still consulted");
        assertEquals(List.of(),
                EmailConsults.requested(integration, "agent-intake", route, "alice@x.com", true, t -> false));
    }
    @Test
    @DisplayName("targets whose names differ only by surrounding spaces are different targets: the one named is the one consulted")
    void namesAreMatchedExactly() {
        var intake = target("intake", "agent-intake");
        intake.setConsultable(List.of(" legal "));
        var legal = target("legal", "agent-legal");
        var spaced = target(" legal ", "agent-other");
        var integration = new ChannelIntegrationConfiguration();
        integration.setTargets(List.of(intake, legal, spaced));
        var route = new RouteDecision(intake, Source.MENTION, List.of(" legal "));

        assertEquals(List.of(spaced), EmailConsults.requested(integration, "agent-intake", route, "alice@x.com", true));
    }
}
