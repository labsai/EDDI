/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The production image offers hybrid post-quantum TLS key exchange by default.
 * <p>
 * Its Red Hat OpenJDK 25 lists {@code X25519MLKEM768} first among the default
 * named groups, so every outbound TLS client that keeps the JDK default offers
 * it, and the servers that support it pick it. Nothing in EDDI configures this:
 * it comes with the base image. A base-image bump to a build without the group
 * would therefore switch post-quantum key exchange off silently — this test
 * makes that a build failure instead of a deployment finding.
 * <p>
 * It reads what the running container reports about itself, through the image's
 * real launcher and {@code JDK_JAVA_OPTIONS}: the startup line of
 * {@code TlsKeyExchangeReport} and the {@code eddi_tls_hybrid_kex_available}
 * gauge.
 */
class ImageTlsGroupsIT extends ContainerBaseIT {

    private static final Pattern STARTUP_LINE = Pattern.compile("TLS defaults: named groups \\[([^\\]]*)]");

    private static final Pattern GAUGE_SAMPLE = Pattern.compile("(?m)^eddi_tls_hybrid_kex_available(?:\\{[^}]*})? (\\S+)$");

    @Test
    @DisplayName("the image's default TLS named groups start with X25519MLKEM768")
    void hybridGroupFirst() {
        Matcher line = STARTUP_LINE.matcher(EDDI.getLogs());
        assertTrue(line.find(), "no 'TLS defaults: named groups [...]' line in the container log; TlsKeyExchangeReport did not run");
        String first = line.group(1).split(",")[0].strip();
        assertEquals("X25519MLKEM768", first,
                "The image's JDK no longer offers X25519MLKEM768 first (default groups: [" + line.group(1) + "]). Hold the base-image "
                        + "bump, or set jdk.tls.namedGroups with the hybrid group first; see docs/cryptography.md, TLS key exchange.");
    }

    @Test
    @DisplayName("the gauge reports hybrid key exchange as available")
    void gaugeIsOne() {
        String scrape = given().get("/q/metrics")
                .then().assertThat()
                .statusCode(200)
                .body(containsString("eddi_tls_hybrid_kex_available"))
                .extract().asString();
        Matcher sample = GAUGE_SAMPLE.matcher(scrape);
        assertTrue(sample.find(), "no eddi_tls_hybrid_kex_available sample in the scrape");
        double value;
        try {
            value = Double.parseDouble(sample.group(1));
        } catch (NumberFormatException e) {
            throw new AssertionError("eddi_tls_hybrid_kex_available is not a number: " + sample.group(1), e);
        }
        assertEquals(1.0, value, "the image offers no hybrid post-quantum TLS group");
    }
}
