/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.net;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.security.NoSuchAlgorithmException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The startup TLS report, fed fixed parameters: the host JDK's own list (which
 * may or may not hold a hybrid group) must not decide the outcome.
 */
class TlsKeyExchangeReportTest {

    private static SSLParameters parameters(String[] groups, String[] protocols) {
        SSLParameters parameters = new SSLParameters();
        parameters.setNamedGroups(groups);
        parameters.setProtocols(protocols);
        return parameters;
    }

    private static double gauge(SimpleMeterRegistry registry) {
        Gauge gauge = registry.find(TlsKeyExchangeReport.GAUGE).gauge();
        assertNotNull(gauge, "the gauge is registered even when nothing could be read");
        return gauge.value();
    }

    @Test
    @DisplayName("the production image's list: hybrid group offered, gauge 1")
    void hybridOffered() {
        var registry = new SimpleMeterRegistry();
        var report = new TlsKeyExchangeReport(registry, () -> parameters(
                new String[]{"X25519MLKEM768", "x25519", "secp256r1", "secp384r1", "secp521r1", "x448", "ffdhe2048"},
                new String[]{"TLSv1.3", "TLSv1.2"}));

        report.report();

        assertEquals(1, report.hybridAvailable());
        assertEquals(1.0, gauge(registry));
    }

    @Test
    @DisplayName("a JDK without the hybrid group: gauge 0")
    void classicalOnly() {
        var registry = new SimpleMeterRegistry();
        var report = new TlsKeyExchangeReport(registry, () -> parameters(
                new String[]{"x25519", "secp256r1", "secp384r1", "secp521r1", "x448", "ffdhe2048"}, new String[]{"TLSv1.3", "TLSv1.2"}));

        report.report();

        assertEquals(0.0, gauge(registry));
    }

    @Test
    @DisplayName("null groups and protocols are read as empty, not as an error")
    void nullLists() {
        var registry = new SimpleMeterRegistry();
        var report = new TlsKeyExchangeReport(registry, () -> parameters(null, null));

        report.report();

        assertEquals(0.0, gauge(registry));
    }

    @Test
    @DisplayName("an unreadable TLS context leaves the gauge at 0 and does not stop startup")
    void unreadable() {
        var registry = new SimpleMeterRegistry();
        var report = new TlsKeyExchangeReport(registry, () -> {
            throw new NoSuchAlgorithmException("no default context");
        });

        report.report();

        assertEquals(0.0, gauge(registry));
    }

    @Test
    @DisplayName("any ML-KEM hybrid counts, in order, whatever its case")
    void hybridGroupNames() {
        assertEquals(List.of("X25519MLKEM768", "SecP384r1MLKEM1024"),
                TlsKeyExchangeReport.hybridGroups(List.of("X25519MLKEM768", "SecP384r1MLKEM1024", "secp384r1")));
        assertEquals(List.of("secp256r1mlkem768"), TlsKeyExchangeReport.hybridGroups(List.of("x25519", "secp256r1mlkem768")));
        assertEquals(List.of(), TlsKeyExchangeReport.hybridGroups(List.of("x25519", "secp384r1", "ffdhe3072")));
    }

    @Test
    @DisplayName("the gauge follows the parameters actually read, not the host JDK")
    void realDefaultsAgreeWithGauge() throws Exception {
        var registry = new SimpleMeterRegistry();
        var report = new TlsKeyExchangeReport(registry);

        report.report();

        var parameters = SSLContext.getDefault().getDefaultSSLParameters();
        String[] groups = parameters.getNamedGroups();
        String[] protocols = parameters.getProtocols();
        boolean hybrid = !TlsKeyExchangeReport.hybridGroups(groups == null ? List.of() : List.of(groups)).isEmpty();
        boolean tls13 = protocols != null && List.of(protocols).contains("TLSv1.3");
        int expected = hybrid && tls13 ? 1 : 0;
        assertEquals(expected, (int) gauge(registry));
    }
}
