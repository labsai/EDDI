/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.llm.mongo;

import ai.labs.eddi.configs.groups.HandoffConfigValidator;
import ai.labs.eddi.configs.hitl.HitlConfigValidation;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.properties.SecretScopeValidation;
import ai.labs.eddi.datastore.AbstractResourceStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.hitl.tools.TaskToolApprovalsResolver;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.modules.llm.impl.RescueOptions;
import ai.labs.eddi.modules.llm.model.AgentOpsConfigValidator;
import ai.labs.eddi.modules.llm.model.DocumentsConfigValidator;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.AnswerToolConfigValidator;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.modules.llm.tools.ToolRateLimiter;
import ai.labs.eddi.modules.llm.tools.ToolDisplayConfigValidator;
import ai.labs.eddi.modules.llm.tools.guardrail.ToolCallGuardrailConfigValidator;
import ai.labs.eddi.modules.llm.tools.quota.ToolQuotaConfigValidator;
import ai.labs.eddi.modules.llm.model.ToolContextConfigValidator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * @author ginccc
 */
@ApplicationScoped
public class LlmStore extends AbstractResourceStore<LlmConfiguration> implements ILlmStore {

    private static final Logger LOGGER = Logger.getLogger(LlmStore.class);

    @Inject
    public LlmStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder) {
        super(storageFactory, "llms", documentBuilder, LlmConfiguration.class);
    }

    @Override
    public IResourceStore.IResourceId create(LlmConfiguration content) throws IResourceStore.ResourceStoreException {
        validateTaskToolApprovals(content);
        return super.create(content);
    }

    @Override
    @IResourceStore.ConfigurationUpdate
    public Integer update(String id, Integer version, LlmConfiguration content)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        validateTaskToolApprovals(content);
        return super.update(id, version, content);
    }

    /**
     * Validates every LLM task at save time: the per-task {@code toolApprovals}
     * override (tool-level HITL, mirroring the agent-level validation seam), tool
     * guardrails, quotas, display, handoff, agent-ops, documents, secret scopes,
     * rate limits, response validation and the answer-tool settings. A violation
     * throws; the strict-mode approval implications only log a warning. Field paths
     * in the messages keep the legacy {@code langchain.task[i]} prefix.
     */
    private static void validateTaskToolApprovals(LlmConfiguration content) {
        if (content == null || content.tasks() == null) {
            return;
        }
        for (int i = 0; i < content.tasks().size(); i++) {
            LlmConfiguration.Task task = content.tasks().get(i);
            if (task != null) {
                String fieldPath = "langchain.task[" + i + "].toolApprovals";
                HitlConfigValidation.validateToolApprovals(task.getToolApprovals(), fieldPath);
                ToolCallGuardrailConfigValidator.validate(task.getToolCallGuardrails(), "langchain.task[" + i + "].toolCallGuardrails");
                ToolQuotaConfigValidator.validate(task.getToolQuotas(), "langchain.task[" + i + "].toolQuotas");
                ToolDisplayConfigValidator.validate(task.getToolDisplay(), "langchain.task[" + i + "].toolDisplay");
                HandoffConfigValidator.validateTask(task.getTeamHandoff(), "langchain.task[" + i + "].teamHandoff");
                AgentOpsConfigValidator.validate(task.getAgentOps(), "langchain.task[" + i + "].agentOps");
                DocumentsConfigValidator.validate(task.getDocuments(), "langchain.task[" + i + "].documents");
                ToolContextConfigValidator.validate(task.getToolContext(), task.getMaxContextTokens(), "langchain.task[" + i + "].toolContext");
                SecretScopeValidation.validate(task.getPreRequest(), "langchain.task[" + i + "].preRequest");
                SecretScopeValidation.validate(task.getPostResponse(), "langchain.task[" + i + "].postResponse");
                ToolRateLimiter.validateLimits(task.getDefaultRateLimit(), task.getToolRateLimits(), "langchain.task[" + i + "]");
                RescueOptions.validate(task.getResponseValidation(), task.getFieldAliases(), "langchain.task[" + i + "]",
                        convertsToObject(task));
                warnStrictModeImplications(task.getToolApprovals(), fieldPath);
                // answerMode: the terminal reply tool (convertToObject + object-root
                // responseSchema, no name collision).
                AnswerToolConfigValidator.validate(task, "langchain.task[" + i + "]");
            }
        }
    }

    /**
     * Whether the task's {@code convertToObject} parameter will turn the JSON parse
     * on: a literal value must be exactly {@code true} (ignoring case, not
     * trimmed), as the runtime reads it with {@code Boolean.parseBoolean}, so
     * {@code "yes"} or an empty string is off; a templated value is given the
     * benefit of the doubt, and an absent one is {@code false}.
     */
    private static boolean convertsToObject(LlmConfiguration.Task task) {
        String value = task.getParameters() != null ? task.getParameters().get("convertToObject") : null;
        return value != null && ("true".equalsIgnoreCase(value) || TemplatingEngine.containsTemplateExpression(value));
    }

    /**
     * Save-time visibility for settings the STRICT combination mode (the default of
     * {@code eddi.hitl.tool.task-approvals.mode}) will not honour as written. A
     * warning, not a rejection: the config is legal, {@code replace} mode honours
     * it fully, and an already-stored document must never brick — but an author who
     * expects a task-level exemption or AUTO_APPROVE to take effect should learn at
     * save time, not from a pause that never lifts.
     */
    private static void warnStrictModeImplications(ToolApprovalsConfig cfg, String fieldPath) {
        if (cfg == null || TaskToolApprovalsResolver.configuredMode() != TaskToolApprovalsResolver.Mode.STRICT) {
            // In `replace` mode these settings ARE honoured verbatim — warning that
            // they are ignored would be flatly wrong, and a warning authors learn to
            // disregard is worse than none.
            return;
        }
        if (cfg.getExempt() != null && !cfg.getExempt().isEmpty()) {
            LOGGER.warnf("%s.exempt is IGNORED under eddi.hitl.tool.task-approvals.mode=strict: "
                    + "task-level exemptions cannot loosen the agent-level gate. Set the mode to 'replace' if this "
                    + "task is deliberately looser than its agent.", fieldPath);
        }
        if (cfg.getTimeoutPolicy() == HitlTimeoutPolicy.AUTO_APPROVE) {
            LOGGER.warnf("%s.timeoutPolicy=AUTO_APPROVE is DEMOTED to WAIT_INDEFINITELY under "
                    + "eddi.hitl.tool.task-approvals.mode=strict unless the agent-level policy is itself "
                    + "AUTO_APPROVE.", fieldPath);
        }
        if (cfg.getRules() != null) {
            for (var rule : cfg.getRules()) {
                if (rule != null && rule.getTimeoutPolicy() == HitlTimeoutPolicy.AUTO_APPROVE) {
                    LOGGER.warnf("%s.rules[match='%s'].timeoutPolicy=AUTO_APPROVE is DEMOTED to WAIT_INDEFINITELY "
                            + "under eddi.hitl.tool.task-approvals.mode=strict.", fieldPath, rule.getMatch());
                }
            }
        }
    }
}
