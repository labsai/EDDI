/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.net;

import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Logs, once at startup, which TLS named groups and protocols the JVM offers by
 * default, and whether a hybrid post-quantum key-exchange group (a name
 * containing {@code MLKEM}, such as {@code X25519MLKEM768}) is among them.
 * <p>
 * Every client that leaves the named groups at the JDK default inherits this
 * list: the JDK {@code HttpClient}, raw {@code SSLSocket}s such as the mail
 * connector's, and — when EDDI terminates TLS itself — the HTTP server. The
 * production image's JDK offers {@code X25519MLKEM768} first; other JDK 25
 * builds may not, and a {@code jdk.tls.namedGroups} setting that omits it turns
 * it off. Both cases are silent in the JDK, so this report is what makes them
 * visible: an INFO line when the group is offered, a WARN when it is not, and
 * the gauge {@value #GAUGE} (1 or 0) for dashboards and alerts.
 * <p>
 * The gauge says what EDDI <em>offers</em>. A peer without the hybrid group
 * still negotiates a classical one; which group a handshake used is visible
 * only with {@code -Djavax.net.debug=ssl:handshake}. Operator guidance is in
 * {@code docs/cryptography.md}, section "TLS key exchange".
 */
@ApplicationScoped
@Startup
public class TlsKeyExchangeReport {

    private static final Logger LOGGER = Logger.getLogger(TlsKeyExchangeReport.class);

    static final String GAUGE = "eddi.tls.hybrid.kex.available";

    /** The JSSE system property that replaces the default named-group list. */
    static final String NAMED_GROUPS_PROPERTY = "jdk.tls.namedGroups";

    private final MeterRegistry meterRegistry;
    private final Callable<SSLParameters> defaults;

    /**
     * Backing value of the gauge. A field, not a boxed literal: Micrometer holds
     * gauge state weakly, and a value nothing else references would be collected.
     */
    private final AtomicInteger hybridAvailable = new AtomicInteger(0);

    @Inject
    public TlsKeyExchangeReport(MeterRegistry meterRegistry) {
        this(meterRegistry, () -> SSLContext.getDefault().getDefaultSSLParameters());
    }

    /** For tests: the parameters come from the caller, not from the host JDK. */
    TlsKeyExchangeReport(MeterRegistry meterRegistry, Callable<SSLParameters> defaults) {
        this.meterRegistry = meterRegistry;
        this.defaults = defaults;
    }

    @PostConstruct
    void report() {
        meterRegistry.gauge(GAUGE, hybridAvailable, AtomicInteger::get);

        SSLParameters parameters;
        try {
            parameters = defaults.call();
        } catch (Exception e) {
            LOGGER.warnf("TLS defaults: could not be read (%s); hybrid post-quantum key exchange cannot be confirmed.", e.toString());
            return;
        }

        List<String> groups = parameters.getNamedGroups() == null ? List.of() : Arrays.asList(parameters.getNamedGroups());
        List<String> protocols = parameters.getProtocols() == null ? List.of() : Arrays.asList(parameters.getProtocols());
        List<String> hybrid = hybridGroups(groups);
        // Hybrid key exchange exists only in TLS 1.3: a default context that does not
        // offer it cannot use a hybrid group, whatever the group list says.
        boolean offered = !hybrid.isEmpty() && protocols.contains("TLSv1.3");
        hybridAvailable.set(offered ? 1 : 0);

        String configured = System.getProperty(NAMED_GROUPS_PROPERTY);
        String source = configured == null || configured.isBlank() ? "JDK default" : NAMED_GROUPS_PROPERTY + "=" + configured;
        if (!offered) {
            LOGGER.warnf("TLS defaults: named groups %s (%s); protocols %s; hybrid post-quantum key exchange: NOT offered. "
                    + "Outbound TLS uses classical key exchange only, which traffic recorded today does not survive. "
                    + "Run on a JDK that offers X25519MLKEM768 (the production image does), and keep it first in any "
                    + "jdk.tls.namedGroups list. See docs/cryptography.md, TLS key exchange.", groups, source, protocols);
        } else {
            LOGGER.infof("TLS defaults: named groups %s (%s); protocols %s; hybrid post-quantum key exchange: offered (%s)", groups, source,
                    protocols, String.join(", ", hybrid));
        }
    }

    /** The groups whose name marks a hybrid ML-KEM key exchange, in order. */
    static List<String> hybridGroups(List<String> groups) {
        return groups.stream().filter(group -> group != null && group.toUpperCase(Locale.ROOT).contains("MLKEM")).toList();
    }

    /** The gauge's current value: 1 when a hybrid group is offered. */
    int hybridAvailable() {
        return hybridAvailable.get();
    }
}
