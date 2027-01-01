/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility;
import ai.labs.eddi.engine.documents.index.DocumentIndexLookup;
import ai.labs.eddi.engine.documents.summary.SummaryModel;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard.UseCheck;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Who may make an LLM task use another configuration it only names by id:
 * {@code documents.large.summary.llm} (an LLM configuration, whose model writes
 * the summaries) and {@code documents.index.rag} (a knowledge base its
 * documents are indexed in).
 * <p>
 * The engine reads the named configuration below the access guard and uses what
 * its owner stored there — a literal key, an endpoint, the server's own cloud
 * identity. So naming one is using it, as with a workflow step
 * ({@code RestWorkflowStore.requireAccessToReferences}), and it is checked
 * twice:
 * <ul>
 * <li><b>When the document is written</b> ({@link #requireMayReference}), on
 * every door of the LLM store: the writer needs {@code VIEW} on the named
 * configuration, and may not reach a restricted provider through it.</li>
 * <li><b>When it runs</b> ({@link #agentMayUse}): the agent's owner needs
 * {@code VIEW} at that moment. A share can be withdrawn, and a document may
 * have been saved before the first check existed.</li>
 * </ul>
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class ConfigurationReferenceAccess {

    private static final Logger LOGGER = Logger.getLogger(ConfigurationReferenceAccess.class);

    /** What a task names. */
    private enum Kind {
        SUMMARY_MODEL("documents.large.summary.llm", "an LLM configuration", "The agent cannot summarize documents."), DOCUMENT_INDEX(
                "documents.index.rag", "a RAG configuration", "The agent searches documents by words only, not by meaning.");

        private final String field;
        private final String what;
        private final String effect;

        Kind(String field, String what, String effect) {
            this.field = field;
            this.what = what;
            this.effect = effect;
        }
    }

    /**
     * One reference.
     *
     * @param task
     *            the task's {@code id}, or its position when it has none
     * @param id
     *            the named configuration's id
     * @param written
     *            the reference as written, version included
     */
    private record Named(Kind kind, String task, String id, String written, String path, LlmConfiguration.Task in) {

        String target() {
            return kind + "|" + id;
        }

        String exact() {
            return kind + "|" + task + "|" + written;
        }

        /** Whether {@code other} is the same field of the same task. */
        boolean sameField(Named other) {
            return kind == other.kind && task.equals(other.task);
        }

        void rewrite(String reference) {
            if (kind == Kind.SUMMARY_MODEL) {
                in.getDocuments().getLarge().getSummary().setLlm(reference);
            } else {
                in.getDocuments().getIndex().setRag(reference);
            }
        }
    }

    private final ResourceAccessGuard guard;
    private final LlmProviderAuthorPolicy providerPolicy;
    private final Supplier<ILlmStore> llmStore;
    private final Supplier<IRagStore> ragStore;

    @Inject
    public ConfigurationReferenceAccess(ResourceAccessGuard guard, LlmProviderAuthorPolicy providerPolicy, Instance<ILlmStore> llmStore,
            Instance<IRagStore> ragStore) {
        this(guard, providerPolicy, llmStore::get, ragStore::get);
    }

    /** Explicit collaborators (tests). */
    public ConfigurationReferenceAccess(ResourceAccessGuard guard, LlmProviderAuthorPolicy providerPolicy, Supplier<ILlmStore> llmStore,
            Supplier<IRagStore> ragStore) {
        this.guard = guard;
        this.providerPolicy = providerPolicy;
        this.llmStore = llmStore;
        this.ragStore = ragStore;
    }

    /**
     * Refuses a write whose {@code candidate} names a configuration the caller may
     * not use.
     * <p>
     * A reference {@code stored} already had passes, so an editor can go on editing
     * a document an administrator wired up: the same configuration needs no
     * {@code VIEW} again, in whatever version, and the same reference on the same
     * task is not asked about its provider again. A configuration that does not
     * exist and one the caller may not view get the same answer.
     *
     * @param stored
     *            the version being replaced; null for a new document, a copy
     *            included
     * @param existing
     *            whether {@code candidate} exists already and is being copied: a
     *            configuration that does not exist then only logs a warning for a
     *            caller who may see everything. An import or a sync calls
     *            {@link #dropUnusable} first
     * @throws ForbiddenException
     *             403 naming the field
     * @throws IllegalArgumentException
     *             400 when a caller who may see everything names an LLM
     *             configuration that does not exist
     */
    public void requireMayReference(LlmConfiguration candidate, LlmConfiguration stored, boolean existing) {
        List<Named> wanted = references(candidate);
        if (wanted.isEmpty()) {
            return;
        }
        Set<String> storedTargets = new HashSet<>();
        Set<String> storedExact = new HashSet<>();
        for (Named named : references(stored)) {
            storedTargets.add(named.target());
            storedExact.add(named.exact());
        }
        if (repeatsTaskId(candidate) || repeatsTaskId(stored)) {
            // The id no longer names one task, so nothing is carried over by it.
            storedExact.clear();
        }
        for (Named named : wanted) {
            if (storedExact.contains(named.exact())) {
                continue;
            }
            boolean seesEverything = guard.seesEverything();
            boolean mayView = seesEverything || storedTargets.contains(named.target()) || guard.hasAccess(named.id(), AccessLevel.VIEW);
            if (mayView && !storedTargets.contains(named.target()) && !guard.accessOutlastsRequest(named.id(), AccessLevel.VIEW)) {
                // Saved, it would be refused at every run: nobody knows the owner's teams then.
                throw forbidden(named.path() + " names a configuration that you may view only as a member of a team, and this deployment does "
                        + "not record who is in which team (eddi.workspaces.directory.enabled), so a running agent could not use it. Ask its "
                        + "owner to share it with you personally.");
            }
            Object model = mayView ? modelOf(named) : null;
            if (model == null) {
                refuseMissing(named, seesEverything, existing);
            } else if (providerPolicy != null && providerPolicy.refusesNamedModel(model)) {
                throw forbidden(named.path() + " names a configuration that runs on a restricted provider ("
                        + LlmProviderAuthorPolicy.RESTRICTED_PROVIDERS_PROPERTY + ", "
                        + LlmProviderAuthorPolicy.RESTRICTED_EMBEDDING_PROVIDERS_PROPERTY
                        + "). Only eddi-admin may point a task at one — ask an administrator to save it.");
            }
        }
    }

    /**
     * Takes out of an imported or synced document the references it cannot keep
     * here: to a configuration that does not exist — the usual case, since an id of
     * the instance it comes from means nothing here — or that the caller may not
     * use. The rest of the document is worth importing without them. Where
     * {@code stored}, the version being replaced, has a reference of its own on the
     * same task, that one stays.
     *
     * @return one finding per reference, for whoever imports; the same words
     *         whether the configuration is missing or not theirs to see
     */
    public List<String> dropUnusable(LlmConfiguration incoming, LlmConfiguration stored) {
        List<String> findings = new ArrayList<>();
        List<Named> before = references(stored);
        for (Named named : references(incoming)) {
            boolean usable = before.stream().anyMatch(old -> old.exact().equals(named.exact()))
                    || (guard.seesEverything() || before.stream().anyMatch(old -> old.target().equals(named.target()))
                            || guard.hasAccess(named.id(), AccessLevel.VIEW) && guard.accessOutlastsRequest(named.id(), AccessLevel.VIEW))
                            && modelOf(named) != null;
            if (usable) {
                continue;
            }
            String kept = before.stream().filter(named::sameField).map(Named::written).findFirst().orElse(null);
            named.rewrite(kept);
            findings.add(named.path() + " named " + named.kind().what + " (" + named.id() + ") that does not exist here or that you may not use; "
                    + (kept == null ? "it was left out" : "the one set here was kept") + ". Set it to a configuration of this instance.");
        }
        return findings;
    }

    private static void refuseMissing(Named named, boolean seesEverything, boolean existing) {
        if (!seesEverything) {
            throw forbidden(named.path() + " names " + named.kind().what + " that does not exist or that you may not view. Ask its owner to "
                    + "share it with you.");
        }
        if (named.kind() == Kind.DOCUMENT_INDEX) {
            // The store's own check (DocumentIndexEligibility) refuses it with its reason.
            return;
        }
        String message = named.path() + " names an LLM configuration that does not exist: " + named.id();
        if (!existing) {
            throw new IllegalArgumentException(message);
        }
        LOGGER.warnf("LLM config import, sync, upgrade or copy accepted with a problem that a new save would refuse: %s", sanitize(message));
    }

    /**
     * Whether an agent may use a configuration its task names, now: its owner, on
     * their own account or through a team, or the team space it lives in, may view
     * it. Fails closed when that cannot be read.
     */
    public boolean agentMayUse(String agentId, String configurationId) {
        return guard.checkOwnerLevel(agentId, configurationId, AccessLevel.VIEW) == UseCheck.ALLOWED;
    }

    /**
     * The references in {@code configuration} that will not work when
     * {@code agentId} runs it, one sentence each: to a configuration its owner may
     * not view or that does not exist. Nothing for an agent that is not recorded
     * yet, whose owner nobody knows.
     */
    List<String> unusableBy(String agentId, LlmConfiguration configuration) {
        List<Named> named = references(configuration);
        if (named.isEmpty() || guard.settings().isEnforcing() && !guard.isRecorded(agentId)) {
            return List.of();
        }
        return named.stream().filter(reference -> !agentMayUse(agentId, reference.id()) || modelOf(reference) == null)
                .map(reference -> (reference.in().getId() == null ? "A task" : "Task '" + reference.in().getId() + "'") + " names "
                        + reference.kind().what + " in " + reference.kind().field + " (" + reference.id()
                        + ") that does not exist or that the owner of this agent may not view. " + reference.kind().effect
                        + " Share it with the agent's owner, or name another one.")
                .toList();
    }

    /**
     * What the named configuration would run on — its provider with the parameters,
     * as the authoring policy reads them — or null when it does not exist.
     */
    private Object modelOf(Named named) {
        Map<String, Object> model = new HashMap<>();
        if (named.kind() == Kind.SUMMARY_MODEL) {
            SummaryModel.Reference reference;
            try {
                reference = SummaryModel.parse(named.written());
            } catch (SummaryModel.Unusable e) {
                return null;
            }
            SummaryModel.Found found = SummaryModel.lookup(llmStore.get()).apply(reference);
            if (found == null) {
                return null;
            }
            LlmConfiguration.Task task = SummaryModel.taskOf(found.configuration());
            if (task != null) {
                model.put("type", task.getType());
                model.put("parameters", task.getParameters() == null ? Map.of() : task.getParameters());
            }
            return model;
        }
        RagConfiguration rag = DocumentIndexLookup.of(ragStore.get()).apply(DocumentIndexEligibility.parseReference(named.written()));
        if (rag == null) {
            return null;
        }
        model.put("embeddingProvider", rag.getEmbeddingProvider());
        model.put("embeddingParameters", rag.getEmbeddingParameters() == null ? Map.of() : rag.getEmbeddingParameters());
        return model;
    }

    /**
     * Every reference that parses. One that does not is refused by the store's own
     * validation, and names nothing the engine could read.
     */
    private static List<Named> references(LlmConfiguration configuration) {
        List<Named> references = new ArrayList<>();
        if (configuration == null || configuration.tasks() == null) {
            return references;
        }
        for (int i = 0; i < configuration.tasks().size(); i++) {
            LlmConfiguration.Task task = configuration.tasks().get(i);
            DocumentsConfig documents = task == null ? null : task.getDocuments();
            if (documents == null) {
                continue;
            }
            String key = hasId(task) ? "id=" + task.getId().trim() : "#" + i;
            String path = "langchain.task[" + i + "].";
            if (documents.getLarge() != null && documents.getLarge().getSummary() != null) {
                String written = documents.getLarge().getSummary().getLlm();
                try {
                    if (written != null) {
                        references.add(new Named(Kind.SUMMARY_MODEL, key, SummaryModel.parse(written).id(), written.strip(),
                                path + Kind.SUMMARY_MODEL.field, task));
                    }
                } catch (SummaryModel.Unusable e) {
                    LOGGER.debugf("%s%s names no configuration", path, Kind.SUMMARY_MODEL.field);
                }
            }
            if (documents.getIndex() != null) {
                String written = documents.getIndex().getRag();
                try {
                    if (written != null) {
                        references.add(new Named(Kind.DOCUMENT_INDEX, key, DocumentIndexEligibility.parseReference(written).id(), written.strip(),
                                path + Kind.DOCUMENT_INDEX.field, task));
                    }
                } catch (IllegalArgumentException e) {
                    LOGGER.debugf("%s%s names no configuration", path, Kind.DOCUMENT_INDEX.field);
                }
            }
        }
        return references;
    }

    private static boolean hasId(LlmConfiguration.Task task) {
        return task.getId() != null && !task.getId().isBlank();
    }

    private static boolean repeatsTaskId(LlmConfiguration configuration) {
        if (configuration == null || configuration.tasks() == null) {
            return false;
        }
        Set<String> ids = new HashSet<>();
        return configuration.tasks().stream().anyMatch(task -> task != null && hasId(task) && !ids.add(task.getId().trim()));
    }

    private static ForbiddenException forbidden(String message) {
        return new ForbiddenException(message, Response.status(Response.Status.FORBIDDEN).entity(Map.of("error", message))
                .type(MediaType.APPLICATION_JSON).build());
    }
}
