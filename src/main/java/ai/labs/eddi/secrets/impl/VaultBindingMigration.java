/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.secrets.ISecretProvider.SecretProviderException;
import ai.labs.eddi.secrets.impl.VaultSecretProvider.BindingMigration;
import ai.labs.eddi.secrets.model.SecretReference;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Runs the vault's binding migration once per start and tells the operator what
 * it found.
 * <p>
 * The work is {@link VaultSecretProvider#migrateBindings}; this class only
 * decides when (after the vault is available, off the startup thread, so a
 * large vault does not slow the boot) and writes the report. An operator who
 * upgrades should not have to find a secret whose grant is no longer believed
 * by an agent failing: the secrets that need a decision are named here, in one
 * line each, with the call that settles them.
 */
@ApplicationScoped
public class VaultBindingMigration {

    private static final Logger LOGGER = Logger.getLogger(VaultBindingMigration.class);

    /** More than this many names are not worth a log line each. */
    private static final int MAX_NAMED = 50;

    private final VaultSecretProvider vault;

    @Inject
    public VaultBindingMigration(VaultSecretProvider vault) {
        this.vault = vault;
    }

    /**
     * Default observer priority, which runs after {@code VaultSecretProvider}
     * settles its availability.
     */
    void onStartup(@Observes StartupEvent event) {
        OrgJobs.run("startup:VaultBindingMigration.onStartup", () -> {
            if (vault.isAvailable()) {
                Thread.ofVirtual().name("vault-binding-migration").start(this::runAndReport);
            }
        });
    }

    /** Runs the pass and logs its result; never throws. */
    void runAndReport() {
        try {
            for (String line : report(vault.migrateBindings(), vault.unboundDataRetired())) {
                if (line.startsWith("[SECURITY]")) {
                    LOGGER.error(line);
                } else {
                    LOGGER.info(line);
                }
            }
        } catch (SecretProviderException | RuntimeException e) {
            LOGGER.warnf("[VAULT] The binding migration did not finish and runs again at the next start: %s", sanitize(e.getMessage()));
        }
    }

    /** The lines to log for one pass; nothing when it had nothing to say. */
    static List<String> report(BindingMigration result, boolean unboundRetired) {
        List<String> lines = new ArrayList<>();
        if (result.grantsTagged() > 0) {
            lines.add("[VAULT] Tagged the grant lists of " + result.grantsTagged() + " secret(s) written before grant lists were tagged"
                    + (result.grantWindowEnds() != null ? "; rows without a tag are accepted until " + result.grantWindowEnds() + "." : "."));
        }
        if (!result.grantsRefused().isEmpty()) {
            StringBuilder names = new StringBuilder();
            List<SecretReference> refused = result.grantsRefused();
            for (int i = 0; i < Math.min(refused.size(), MAX_NAMED); i++) {
                names.append(i == 0 ? "" : ", ").append(sanitize(refused.get(i).tenantId())).append('/').append(sanitize(refused.get(i).keyName()));
            }
            if (refused.size() > MAX_NAMED) {
                names.append(", and ").append(refused.size() - MAX_NAMED).append(" more");
            }
            lines.add("[SECURITY] " + refused.size() + " secret(s) are not handed out because their allowed agents or allowed hosts were "
                    + "changed outside EDDI and cannot be verified: " + names + ". Agents that use them fail until an administrator has "
                    + "looked at each (GET /secretstore/secrets/{tenantId} marks them with grantUnverified) and confirmed it with "
                    + "POST /secretstore/secrets/{tenantId}/{keyName}/grant/accept, or all of them with "
                    + "POST /secretstore/secrets/admin/accept-stored-grants.");
        }
        if (result.unboundResealed() > 0) {
            lines.add("[VAULT] Re-sealed " + result.unboundResealed() + " value(s) that were sealed before ciphertexts were bound to their "
                    + "rows.");
        }
        if (result.unboundLeft() > 0) {
            lines.add("[VAULT] " + result.unboundLeft() + " sealed row(s) still hold a value that is not bound to its row"
                    + (unboundRetired
                            ? " and are not opened under the current setting. If they are yours, set "
                                    + "eddi.vault.accept-unbound-legacy-data=true and restart; the start re-seals them."
                            : ". They keep opening; the next start tries again, and POST /secretstore/secrets/{tenantId}/rotate-dek "
                                    + "re-seals them as well."));
        } else if (result.unboundRetiresAt() != null && !unboundRetired) {
            lines.add("[VAULT] Every sealed value is bound to its row. From " + result.unboundRetiresAt() + " a value sealed without that "
                    + "binding is no longer opened. Set eddi.vault.accept-unbound-legacy-data=false to make this independent of the "
                    + "database, or =true to keep opening such values.");
        }
        return lines;
    }
}
