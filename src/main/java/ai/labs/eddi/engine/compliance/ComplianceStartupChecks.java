/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.compliance;

import ai.labs.eddi.engine.org.OrgJobs;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import ai.labs.eddi.utils.LogBanner;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;

/**
 * Startup checks that warn operators about compliance-relevant configuration
 * gaps. These are advisory warnings, not hard blocks — EDDI runs fine without
 * them, but regulated deployments (HIPAA, EU AI Act) require attention.
 * <p>
 * Suppress individual warnings via configuration properties.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
public class ComplianceStartupChecks {

    private static final Logger LOGGER = Logger.getLogger("ai.labs.eddi.COMPLIANCE");

    private final boolean tlsConfigured;
    private final boolean dbEncryptionAcknowledged;
    private final String vaultMasterKey;
    private final boolean auditEnabled;
    private final boolean auditSigningRequired;
    private final String auditHmacKey;

    public ComplianceStartupChecks(Optional<List<String>> sslCertFiles, Optional<List<String>> sslKeyFiles, Optional<String> sslKeyStoreFile,
            boolean dbEncryptionAcknowledged, Optional<String> vaultMasterKey, boolean auditEnabled, boolean auditSigningRequired) {
        this(sslCertFiles, sslKeyFiles, sslKeyStoreFile, dbEncryptionAcknowledged, vaultMasterKey, auditEnabled, auditSigningRequired,
                Optional.empty());
    }

    @Inject
    public ComplianceStartupChecks(
            @ConfigProperty(name = "quarkus.http.ssl.certificate.files") Optional<List<String>> sslCertFiles,
            @ConfigProperty(name = "quarkus.http.ssl.certificate.key-files") Optional<List<String>> sslKeyFiles,
            @ConfigProperty(name = "quarkus.http.ssl.certificate.key-store-file") Optional<String> sslKeyStoreFile,
            @ConfigProperty(name = "eddi.compliance.database-encryption-acknowledged",
                            defaultValue = "false") boolean dbEncryptionAcknowledged,
            @ConfigProperty(name = "eddi.vault.master-key") Optional<String> vaultMasterKey,
            @ConfigProperty(name = "eddi.audit.enabled", defaultValue = "true") boolean auditEnabled,
            @ConfigProperty(name = "eddi.compliance.audit-signing-required",
                            defaultValue = "false") boolean auditSigningRequired,
            @ConfigProperty(name = "eddi.audit.hmac-key") Optional<String> auditHmacKey) {
        // The real Quarkus keys are plural: quarkus.http.ssl.certificate.files and
        // .key-files. This check read the singular "…certificate.file", which no
        // working TLS configuration ever sets, so an operator who terminated TLS in
        // Quarkus correctly still got the warning on every boot. Worse in the other
        // direction: following the old banner and setting the singular key silenced
        // the warning while Quarkus ignored it, so the check reported satisfied on a
        // plaintext listener. Accept either the PEM pair or a keystore.
        // A certificate without its key does not start a TLS listener, so it must not
        // silence the warning either — that would be the same fail-open the singular
        // key
        // name produced. Quarkus pairs the two lists positionally, so their cardinality
        // has to match as well as their presence.
        this.tlsConfigured = pemPairIsComplete(sslCertFiles, sslKeyFiles) || sslKeyStoreFile.filter(f -> !f.isBlank()).isPresent();
        this.dbEncryptionAcknowledged = dbEncryptionAcknowledged;
        this.vaultMasterKey = vaultMasterKey.orElse("");
        this.auditEnabled = auditEnabled;
        this.auditSigningRequired = auditSigningRequired;
        this.auditHmacKey = auditHmacKey.orElse("");
    }

    void onStartup(@Observes StartupEvent event) {
        OrgJobs.run("startup:ComplianceStartupChecks.onStartup", () -> onStartupBound(event));
    }

    private void onStartupBound(StartupEvent event) {
        if (event != null) {
            LOGGER.debug("Compliance startup checks running.");
        }
        checkTls();
        checkDatabaseEncryption();
        checkAuditSigning();
    }

    /**
     * Surface an unsigned audit ledger.
     * <p>
     * {@code eddi.vault.master-key} ships empty (and so does
     * {@code eddi.audit.hmac-key}), so out of the box {@code AuditLedgerService}
     * derives no HMAC key and writes every entry unsigned — while the documentation
     * presents the ledger as evidence-grade and the EU AI Act Art. 12/19
     * obligations it is sold against assume tamper evidence. This check is what
     * warns about that. It does nothing when the ledger is disabled or either key
     * is set.
     * <p>
     * Advisory by default (an unsigned ledger is still a useful log). Deployments
     * that actually rely on the ledger as evidence set
     * {@code eddi.compliance.audit-signing-required=true} and get a hard startup
     * failure instead of a warning they will scroll past.
     */
    private void checkAuditSigning() {
        // Either secret signs the ledger: the vault master key, or the independent
        // audit key (see AuditKeyring).
        if (!auditEnabled || !vaultMasterKey.isBlank() || !auditHmacKey.isBlank()) {
            return;
        }

        if (auditSigningRequired) {
            throw new IllegalStateException("COMPLIANCE: eddi.compliance.audit-signing-required=true but neither a vault master key nor "
                    + "eddi.audit.hmac-key is configured. "
                    + "Audit ledger entries would be written WITHOUT an HMAC integrity signature and tampering would be undetectable. "
                    + "Set EDDI_VAULT_MASTER_KEY (or the independent EDDI_AUDIT_HMAC_KEY), or disable the requirement.");
        }

        LogBanner.warn(LOGGER, """

                +------------------------------------------------------------------+
                |  COMPLIANCE: Audit ledger is UNSIGNED                            |
                +------------------------------------------------------------------+
                |                                                                  |
                |  Neither a vault master key nor an audit HMAC key is configured, |
                |  so audit entries are written without an HMAC integrity          |
                |  signature. Tampering with the ledger                            |
                |  — editing or deleting entries — cannot be detected, and the     |
                |  /auditstore/verify endpoints can prove nothing.                 |
                |                                                                  |
                |  EU AI Act Arts. 12/19 traceability assumes a tamper-evident     |
                |  record. To enable signing, set either:                          |
                |    EDDI_VAULT_MASTER_KEY=<your-32-char-passphrase>               |
                |    EDDI_AUDIT_HMAC_KEY=<a secret for the ledger alone>           |
                |                                                                  |
                |  To make this a hard startup failure instead of a warning:       |
                |    eddi.compliance.audit-signing-required=true                   |
                |                                                                  |
                |  To suppress entirely, disable the ledger:                       |
                |    eddi.audit.enabled=false                                      |
                +------------------------------------------------------------------+

                """);
    }

    /**
     * Whether {@code quarkus.http.ssl.certificate.files} and {@code …key-files}
     * together describe a usable PEM configuration: both present, neither holding a
     * blank entry, and the same number of entries in each, because Quarkus pairs
     * them by position.
     */
    private static boolean pemPairIsComplete(Optional<List<String>> certFiles, Optional<List<String>> keyFiles) {
        List<String> certs = certFiles.orElse(List.of());
        List<String> keys = keyFiles.orElse(List.of());
        if (certs.isEmpty() || certs.size() != keys.size()) {
            return false;
        }
        return certs.stream().noneMatch(ComplianceStartupChecks::isBlankEntry) && keys.stream().noneMatch(ComplianceStartupChecks::isBlankEntry);
    }

    private static boolean isBlankEntry(String value) {
        return value == null || value.isBlank();
    }

    private void checkTls() {
        if (!tlsConfigured) {
            LogBanner.warn(LOGGER, """

                    +------------------------------------------------------------------+
                    |  COMPLIANCE: No TLS certificate configured                       |
                    +------------------------------------------------------------------+
                    |                                                                  |
                    |  HIPAA (§164.312(e)) and EU AI Act deployments require           |
                    |  encryption in transit for all data containing PII / PHI.        |
                    |                                                                  |
                    |  If TLS is terminated at a reverse proxy (nginx, Traefik, etc.), |
                    |  this warning is safe to ignore.                                 |
                    |                                                                  |
                    |  To suppress, configure TLS directly:                            |
                    |    quarkus.http.ssl.certificate.files=/path/to/cert.pem          |
                    |    quarkus.http.ssl.certificate.key-files=/path/to/key.pem       |
                    |                                                                  |
                    |  See: https://docs.labs.ai/hipaa-compliance                      |
                    +------------------------------------------------------------------+

                    """);
        }
    }

    private void checkDatabaseEncryption() {
        if (!dbEncryptionAcknowledged) {
            LogBanner.warn(LOGGER, """

                    +------------------------------------------------------------------+
                    |  COMPLIANCE: Database encryption status unknown                  |
                    +------------------------------------------------------------------+
                    |                                                                  |
                    |  Conversation memories and user data are stored in the database. |
                    |  HIPAA (§164.312(a)(2)(iv)) requires encryption at rest for PHI. |
                    |                                                                  |
                    |  Ensure your database has encryption enabled:                     |
                    |    MongoDB:    WiredTiger Encryption at Rest (Enterprise)        |
                    |    PostgreSQL: pgcrypto, LUKS, or cloud-managed encryption      |
                    |    Cloud:      AWS EBS / Azure Disk / GCP PD encryption          |
                    |                                                                  |
                    |  Once confirmed, suppress this warning:                           |
                    |    eddi.compliance.database-encryption-acknowledged=true          |
                    |                                                                  |
                    |  See: https://docs.labs.ai/hipaa-compliance                      |
                    +------------------------------------------------------------------+

                    """);
        }
    }
}
