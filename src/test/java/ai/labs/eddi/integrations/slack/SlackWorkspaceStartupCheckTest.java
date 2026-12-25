/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("the startup listing of Slack integrations that declare no workspace")
class SlackWorkspaceStartupCheckTest {

    private final ChannelTargetRouter router = mock(ChannelTargetRouter.class);

    private void integration(String name, String teamId) {
        var config = new ChannelIntegrationConfiguration();
        config.setName(name);
        config.setChannelType("slack");
        Map<String, String> platformConfig = new HashMap<>();
        if (teamId != null) {
            platformConfig.put("teamId", teamId);
        }
        config.setPlatformConfig(platformConfig);
        when(router.getIntegrationByName("slack", name)).thenReturn(Optional.of(config));
    }

    @Test
    @DisplayName("names the integrations without a teamId and the legacy connectors, and not the ones that declare one")
    void listsTheIntegrationsConcerned() {
        when(router.getSigningIdentities("slack")).thenReturn(List.of(new ChannelTargetRouter.SigningIdentity("support", "s1"),
                new ChannelTargetRouter.SigningIdentity("sales", "s2"), new ChannelTargetRouter.SigningIdentity(null, "s3"),
                new ChannelTargetRouter.SigningIdentity("gone", "s4")));
        integration("support", null);
        integration("sales", "T024BE7LD");
        when(router.getIntegrationByName("slack", "gone")).thenReturn(Optional.empty());

        assertEquals(List.of("support", "(legacy connector)"), new SlackWorkspaceStartupCheck(router).check());
    }

    @Test
    @DisplayName("says nothing when every integration declares its workspace")
    void silentWhenNoneIsConcerned() {
        when(router.getSigningIdentities("slack")).thenReturn(List.of(new ChannelTargetRouter.SigningIdentity("sales", "s2")));
        integration("sales", "T024BE7LD");

        assertEquals(List.of(), new SlackWorkspaceStartupCheck(router).check());
    }
}
