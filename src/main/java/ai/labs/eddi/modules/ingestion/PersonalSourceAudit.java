/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.utils.LogSanitizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One audit-ledger entry for each run that reads a person's own account: nobody
 * is present when a schedule spends their grant. No file or folder names.
 */
@ApplicationScoped
public class PersonalSourceAudit {

    private static final Logger LOGGER = Logger.getLogger(PersonalSourceAudit.class);
    static final String ACTION = "connection.ingestion-run";

    private final Instance<AuditLedgerService> auditLedger;

    @Inject
    public PersonalSourceAudit(Instance<AuditLedgerService> auditLedger) {
        this.auditLedger = auditLedger;
    }

    /** Never throws; an ordinary source writes nothing. */
    public void runStarted(String knowledgeBaseId, RagConfiguration knowledgeBase, IngestionSource source, String runId, boolean preview) {
        if (!KnowledgeBaseAudience.readsPersonalAccount(source) || auditLedger == null || !auditLedger.isResolvable()) {
            return;
        }
        try {
            AuditLedgerService ledger = auditLedger.get();
            if (!ledger.isEnabled()) {
                return;
            }
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("action", ACTION);
            input.put("connection", source.getMicrosoft365Files().getConnection());
            input.put("knowledgeBaseId", knowledgeBaseId);
            input.put("sourceId", source.effectiveId());
            input.put("runId", runId);
            input.put("preview", preview);
            ledger.submit(new AuditEntry(UUID.randomUUID().toString(), null, null, null, knowledgeBase.getOwner(), null, 0,
                    "ai.labs.connections.ingestion", "ingestion", 0, 0, input, new LinkedHashMap<>(), null, null, List.of(ACTION), 0.0,
                    Instant.now(), null, null));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not write the audit entry of a run of source '%s': %s", LogSanitizer.sanitize(source.effectiveId()),
                    e.getClass().getSimpleName());
        }
    }
}
