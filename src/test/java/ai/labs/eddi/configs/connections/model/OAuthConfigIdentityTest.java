/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("OAuthConfig identity of a copy pinned to its expanded signing key")
class OAuthConfigIdentityTest {

    private static OAuthConfig jwt(String privateKey) {
        var config = new OAuthConfig();
        config.setTokenUrl("https://idp.example.test/token");
        config.setPrivateKey(privateKey);
        config.setPrivateKeyId("kid-1");
        return config;
    }

    @Test
    @DisplayName("a copy signing with the expansion is the stored connection's identity, not an edit of it")
    void pinnedCopyKeepsTheStoredIdentity() {
        OAuthConfig stored = jwt("${vars:signing-key}");
        OAuthConfig pinned = jwt("${vault:signing-key-v1}");
        pinned.pinIdentityPrivateKey(stored.identityPrivateKey());

        assertTrue(OAuthConfig.sameIdentity(stored, pinned));
        assertTrue(OAuthConfig.sameIdentity(pinned, stored));
        assertEquals(OAuthConfig.identityFingerprint(stored), OAuthConfig.identityFingerprint(pinned));
        assertEquals("${vault:signing-key-v1}", pinned.getPrivateKey(), "it still signs with the expansion");
    }

    @Test
    @DisplayName("a genuinely different key is still another identity, pinned or not")
    void aDifferentKeyIsStillAnEdit() {
        OAuthConfig stored = jwt("${vars:signing-key}");
        OAuthConfig edited = jwt("${vars:other-key}");
        OAuthConfig pinnedEdited = jwt("${vault:signing-key-v1}");
        pinnedEdited.pinIdentityPrivateKey("${vars:other-key}");

        assertFalse(OAuthConfig.sameIdentity(stored, edited));
        assertFalse(OAuthConfig.sameIdentity(stored, pinnedEdited));
        assertNotEquals(OAuthConfig.identityFingerprint(stored), OAuthConfig.identityFingerprint(pinnedEdited));
        // An unpinned copy that merely holds the expansion is a different key.
        assertFalse(OAuthConfig.sameIdentity(stored, jwt("${vault:signing-key-v1}")));
    }
}
