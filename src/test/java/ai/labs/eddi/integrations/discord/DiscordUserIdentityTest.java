/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("DiscordUserIdentity")
class DiscordUserIdentityTest {

    @Test
    void namespacesASnowflake() {
        assertEquals("discord:555555555555555555", DiscordUserIdentity.eddiUserId("555555555555555555"));
    }

    @Test
    @DisplayName("anything but a snowflake is refused, so no separator or other namespace can be smuggled in")
    void refusesNonSnowflakes() {
        List<String> bad = Arrays.asList(null, "", "x", "slack:T1:U2", "555555555555555555:1", "12345");
        for (String value : bad) {
            assertThrows(IllegalArgumentException.class, () -> DiscordUserIdentity.eddiUserId(value), String.valueOf(value));
        }
    }
}
