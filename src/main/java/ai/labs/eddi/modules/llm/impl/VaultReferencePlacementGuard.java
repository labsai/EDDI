/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.model.EmbeddingParameters;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.model.StoreParameters;
import ai.labs.eddi.engine.exception.ErrorResponses;
import ai.labs.eddi.modules.llm.guardrails.impl.ClassifierGuardrail;
import ai.labs.eddi.modules.llm.guardrails.impl.JudgeGuardrail;
import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.apicalls.impl.TemplatePlacement;
import ai.labs.eddi.secrets.VaultDataPlacement;
import ai.labs.eddi.secrets.VaultGrantGate;
import ai.labs.eddi.secrets.VaultReferencePlacement;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The save-time half of {@link VaultReferencePlacement}: refuses to store an
 * LLM or RAG configuration that puts a {@code ${vault:…}} reference into a
 * model parameter that does not carry a credential.
 * <p>
 * The runtime check in {@link ChatModelRegistry} and
 * {@link EmbeddingModelFactory} is the one that holds — it also sees what a
 * {@code ${vars:…}} expands to, and configurations stored before this check
 * existed. This one says so to the editor at the moment of writing, with a 400
 * naming each field, rather than at the first turn. Applied by the REST stores
 * on create, update, patch and duplicate, and by the import and upgrade paths,
 * which create documents directly.
 * <p>
 * A task whose {@code type} is not a registered provider (a {@code ${vars:…}}
 * or a template, resolved per turn) is judged against the credential keys of
 * every provider: what no provider treats as a credential is refused whatever
 * the type turns out to be, and the runtime check judges the rest.
 */
@ApplicationScoped
public class VaultReferencePlacementGuard {

    private final Map<String, Provider<ILanguageModelBuilder>> builders;

    /** Null when built with {@code new}, where custom headers are not judged. */
    private VaultDataPlacement vaultDataPlacement;

    @Inject
    public void useVaultDataPlacement(VaultDataPlacement placement) {
        this.vaultDataPlacement = placement;
    }

    @Inject
    public VaultReferencePlacementGuard(Map<String, Provider<ILanguageModelBuilder>> builders) {
        this.builders = builders;
    }

    /**
     * @throws BadRequestException
     *             with a JSON body naming every misplaced reference, for an
     *             {@link LlmConfiguration} or a {@link RagConfiguration}; any other
     *             document is not checked
     */
    public void requireNone(Object document) {
        List<String> problems = problemsOf(document);
        if (document instanceof LlmConfiguration llm) {
            collectSentAsData(llm, problems);
        }
        if (problems.isEmpty()) {
            return;
        }
        String message = String.join(" ", problems);
        Map<String, Object> body = new LinkedHashMap<>(ErrorResponses.body(ErrorResponses.BAD_REQUEST, message));
        body.put("problems", problems);
        throw new BadRequestException(message,
                Response.status(Response.Status.BAD_REQUEST).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build());
    }

    /**
     * A secret restricted to hosts in a custom header or query parameter that is
     * not a credential: refused as in an httpcall, and under the same conditions
     * (see {@code ApiCallVaultPlacementGuard#requireNone}). Not part of
     * {@link #problemsOf}, which also decides whether an agent deploys: this one
     * depends on the secret's grant, which changes without the configuration.
     */
    private void collectSentAsData(LlmConfiguration llm, List<String> problems) {
        if (vaultDataPlacement == null || vaultDataPlacement.mode() != VaultGrantGate.Mode.ENFORCE) {
            return;
        }
        forEachModel(llm, (path, type, parameters) -> TemplatePlacement.certainInModel(parameters).stream().distinct()
                .filter(use -> SecretReference.DEFAULT_TENANT.equals(use.secret().tenantId())
                        && vaultDataPlacement.isKnownUnsendable(use.secret()))
                .forEach(use -> problems.add(VaultDataPlacement.describe(use, path))));
    }

    /**
     * Every misplaced reference in {@code document}, described; empty when none.
     */
    List<String> problemsOf(Object document) {
        List<String> problems = new ArrayList<>();
        if (document instanceof LlmConfiguration llm) {
            collect(llm, problems);
        } else if (document instanceof RagConfiguration rag) {
            String problem = EmbeddingParameters.findMisplacedVaultReference(rag.getEmbeddingProvider(), rag.getEmbeddingParameters());
            if (problem != null) {
                problems.add(problem);
            }
            String storeProblem = StoreParameters.findMisplacedVaultReference(rag.getStoreType(), rag.getStoreParameters());
            if (storeProblem != null) {
                problems.add(storeProblem);
            }
        }
        return problems;
    }

    private void collect(LlmConfiguration config, List<String> problems) {
        forEachModel(config, (path, type, parameters) -> check(path, type, parameters, problems));
    }

    /** One model an LLM configuration builds. */
    @FunctionalInterface
    public interface ModelVisitor {
        /**
         * @param path
         *            where its parameters stand, e.g. {@code tasks[0].parameters}
         * @param type
         *            the provider, possibly null
         * @param parameters
         *            what reaches its builder, possibly null
         */
        void visit(String path, String type, Map<String, String> parameters);
    }

    /** Visits every model the configuration's tasks build. */
    public static void forEachModel(LlmConfiguration config, ModelVisitor visitor) {
        if (config == null || config.tasks() == null) {
            return;
        }
        for (int i = 0; i < config.tasks().size(); i++) {
            LlmConfiguration.Task task = config.tasks().get(i);
            if (task == null) {
                continue;
            }
            String path = "tasks[" + i + "]";
            visitor.visit(path + ".parameters", task.getType(), modelParameters(task.getParameters()));
            visitGuardrails(path + ".inputGuardrails", task.getInputGuardrails(), visitor);
            visitGuardrails(path + ".outputGuardrails", task.getOutputGuardrails(), visitor);
            LlmConfiguration.ModelCascadeConfig cascade = task.getModelCascade();
            if (cascade == null) {
                continue;
            }
            if (cascade.getSteps() != null) {
                for (int s = 0; s < cascade.getSteps().size(); s++) {
                    LlmConfiguration.CascadeStep step = cascade.getSteps().get(s);
                    if (step == null) {
                        continue;
                    }
                    String type = step.getType() != null && !step.getType().isBlank() ? step.getType() : task.getType();
                    visitor.visit(path + ".modelCascade.steps[" + s + "].parameters", type, step.getParameters());
                }
            }
            LlmConfiguration.JudgeModelConfig judge = cascade.getJudgeModel();
            if (judge != null) {
                visitor.visit(path + ".modelCascade.judgeModel.parameters", judge.getType(), judge.getParameters());
            }
        }
    }

    /**
     * The model-backed guardrails ({@code classifier}, {@code judge}) build a chat
     * model of the provider their {@code provider} parameter names, from every
     * parameter but the type's own — so those are judged against that provider's
     * credential keys, not the task's. Other guardrail types build no model.
     */
    private static void visitGuardrails(String path, List<LlmConfiguration.GuardrailConfig> guardrails, ModelVisitor visitor) {
        if (guardrails == null) {
            return;
        }
        for (int g = 0; g < guardrails.size(); g++) {
            LlmConfiguration.GuardrailConfig guardrail = guardrails.get(g);
            Set<String> ownParameters = guardrail == null ? null : modelGuardrailOwnParameters(guardrail.getType());
            if (ownParameters == null || guardrail.getParameters() == null) {
                continue;
            }
            Map<String, String> model = new HashMap<>(guardrail.getParameters());
            ownParameters.forEach(model::remove);
            visitor.visit(path + "[" + g + "].parameters", guardrail.getParameters().get(GUARDRAIL_PROVIDER), model);
        }
    }

    /** The parameter a model-backed guardrail names its provider in. */
    static final String GUARDRAIL_PROVIDER = "provider";

    /**
     * The keys a model-backed guardrail type keeps from its builder, or null for a
     * type that builds none.
     */
    static Set<String> modelGuardrailOwnParameters(String type) {
        if (type == null) {
            return null;
        }
        return switch (type.trim().toLowerCase(Locale.ROOT)) {
            case ClassifierGuardrail.TYPE -> ClassifierGuardrail.OWN_PARAMETERS;
            case JudgeGuardrail.TYPE -> JudgeGuardrail.OWN_PARAMETERS;
            default -> null;
        };
    }

    /** The parameters that reach a builder: the prompts are never resolved. */
    private static Map<String, String> modelParameters(Map<String, String> parameters) {
        if (parameters == null) {
            return null;
        }
        Map<String, String> model = new HashMap<>(parameters);
        ChatModelRegistry.NON_MODEL_PARAMETERS.forEach(model::remove);
        return model;
    }

    private void check(String path, String type, Map<String, String> parameters, List<String> problems) {
        Set<String> credentials = credentialKeysOf(type);
        String key = VaultReferencePlacement.findMisplaced(parameters, credentials);
        if (key != null) {
            problems.add(VaultReferencePlacement.describe(path + " (type '" + (type == null ? "" : type.trim()) + "')", key, credentials));
        }
    }

    /**
     * The credential keys of the provider {@code type} names, or of every provider
     * when it names none of them.
     */
    Set<String> credentialKeysOf(String type) {
        Provider<ILanguageModelBuilder> provider = type == null ? null : builders.get(type.trim());
        if (provider != null) {
            return provider.get().secretParameters();
        }
        // Computed per call rather than cached: only a save with an unresolved type
        // gets here, and a builder is a cheap object to obtain.
        Set<String> union = new HashSet<>();
        for (Provider<ILanguageModelBuilder> each : builders.values()) {
            union.addAll(each.get().secretParameters());
        }
        return union;
    }
}
