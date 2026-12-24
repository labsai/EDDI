/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.mail.AddressNormalizer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("SendOutGrant")
class SendOutGrantTest {

    @Test
    @DisplayName("names the requester exactly as the mail channel identified the sender")
    void requester() {
        for (String from : List.of("Alice@Example.com", "JÜRGEN@Firma.example", Character.toString(0x212A) + "IM@Example.com",
                Character.toString(0x0130) + "NFO@Example.com")) {
            String sender = AddressNormalizer.normalize(from);

            SendOutGrant.Grant grant = SendOutGrant.parse(SendOutGrant.contextValue("int-1", sender, "row-1", "agent-1", "run-1"));

            assertEquals(new SendOutGrant.Grant("int-1", sender, "row-1", "agent-1", "run-1"), grant);
        }
    }
}
