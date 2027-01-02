/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rest.StoredCredentials;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility;
import ai.labs.eddi.engine.documents.summary.SummaryModel;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.utils.RestUtilities;
import io.quarkus.security.ForbiddenException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Refuses to build on a configuration that stores a credential in plain text
 * unless the caller may {@code EDIT} that configuration.
 * <p>
 * Reading a configuration needs {@code VIEW}, which a {@code published}
 * resource or a share gives, and hides the literal. Naming the configuration in
 * a document of one's own used to need no more than that, and the engine then
 * ran it as stored: an editor of another space sent prompts of their choosing
 * with a key they could not read. So a <em>new</em> reference is refused when
 * it is saved ({@link #requireMayReference}), and an agent that reaches such a
 * configuration is refused when it is deployed ({@link #closedToCaller}), which
 * also covers references stored before this rule.
 * <p>
 * References are followed through the graph: an agent names workflows, a
 * workflow names the configurations of its steps, and an LLM task may name a
 * summary model and a document index of its own. What counts as a literal is
 * {@link StoredCredentials#holdsLiteral}'s answer. Nothing is checked without
 * workspace enforcement, or for an administrator.
 */
@ApplicationScoped
public class StoredCredentialGuard {

    private static final Logger LOGGER = Logger.getLogger(StoredCredentialGuard.class);

    private enum Kind {
        WORKFLOW("workflow"), LLM("LLM configuration"), API_CALLS("API-call configuration"), MCP_CALLS("MCP-call configuration"), RAG(
                "knowledge base"), PARSER("parser configuration");

        private final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    /**
     * One document naming another.
     *
     * @param version
     *            null for "the current one"
     * @param followed
     *            whether what the named document names is run too. Not for a
     *            summary model: only its provider and parameters are used
     */
    private record Reference(Kind kind, String id, Integer version, boolean followed) {

        boolean sameResource(Reference other) {
            return kind == other.kind && id.equals(other.id);
        }
    }

    private final ResourceAccessGuard accessGuard;
    private final IDocumentDescriptorStore descriptorStore;
    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;
    private final ILlmStore llmStore;
    private final IApiCallsStore apiCallsStore;
    private final IMcpCallsStore mcpCallsStore;
    private final IRagStore ragStore;
    private final IParserStore parserStore;

    @Inject
    public StoredCredentialGuard(ResourceAccessGuard accessGuard, IDocumentDescriptorStore descriptorStore, IAgentStore agentStore,
            IWorkflowStore workflowStore, ILlmStore llmStore, IApiCallsStore apiCallsStore, IMcpCallsStore mcpCallsStore, IRagStore ragStore,
            IParserStore parserStore) {
        this.accessGuard = accessGuard;
        this.descriptorStore = descriptorStore;
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.llmStore = llmStore;
        this.apiCallsStore = apiCallsStore;
        this.mcpCallsStore = mcpCallsStore;
        this.ragStore = ragStore;
        this.parserStore = parserStore;
    }

    /**
     * Refuses {@code document} when it names, directly or through what it names, a
     * configuration holding a literal credential the caller may not edit.
     *
     * @param document
     *            an agent, workflow, LLM or group configuration about to be stored;
     *            any other type names nothing that runs
     * @param replaced
     *            the stored version an update replaces, or null for a create or a
     *            copy. A resource it already names needs no new justification, at
     *            any version, as in {@code RestWorkflowStore}: deployment asks
     *            again. For a group, which is never deployed, only the very version
     *            it names is carried over: an older one may still hold the literal
     *            its owner has since moved into the vault
     * @throws ForbiddenException
     *             naming the configurations concerned and what to do, or when one
     *             of them could not be read
     */
    public void requireMayReference(Object document, Object replaced) {
        if (document == null || accessGuard.seesEverything()) {
            return;
        }
        List<Reference> carriedOver = referencesOf(replaced);
        boolean deployed = !(document instanceof AgentGroupConfiguration);
        List<Reference> added = referencesOf(document).stream()
                .filter(reference -> carriedOver.stream().noneMatch(kept -> deployed ? kept.sameResource(reference) : kept.equals(reference)))
                .toList();
        refuse(closedAmong(added), "");
    }

    /**
     * {@link #requireMayReference} for a duplicate that goes on naming the
     * original's configurations, saying that a deep copy does not.
     */
    public void requireMayCopyShallow(Object document) {
        if (document != null && !accessGuard.seesEverything()) {
            refuse(closedAmong(referencesOf(document)),
                    " Or duplicate with deepCopy=true: that copies the configurations its steps name too, without their credentials. "
                            + "A summary model or document index that an LLM task names is not copied and stays refused.");
        }
    }

    private void refuse(List<String> closed, String alternative) {
        if (!closed.isEmpty()) {
            LOGGER.warnf("Save refused: '%s' names configuration(s) with a stored plaintext credential they may not edit: %s",
                    sanitize(accessGuard.currentPrincipal()), sanitize(String.valueOf(closed)));
            throw new ForbiddenException("Access denied: this configuration uses " + refusal(closed) + alternative);
        }
    }

    /**
     * The configurations one agent version reaches that hold a literal credential
     * the caller may not edit, described for a message. Empty for an administrator,
     * without workspace enforcement, and for an agent that does not exist.
     *
     * @throws ForbiddenException
     *             when a configuration could not be read
     */
    public List<String> closedToCaller(String agentId, Integer agentVersion) {
        if (accessGuard.seesEverything()) {
            return List.of();
        }
        AgentConfiguration agent;
        try {
            agent = agentStore.read(agentId, agentVersion);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return List.of();
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            throw unreadable("agent", agentId, e);
        }
        return closedAmong(referencesOf(agent));
    }

    /**
     * The sentence about {@code closed} that follows "this agent uses" or "this
     * configuration uses".
     */
    static String refusal(List<String> closed) {
        boolean one = closed.size() == 1;
        return (one ? "a configuration that stores" : closed.size() + " configurations that store")
                + " a credential in plain text and that you may not "
                + "edit: " + String.join(", ", closed) + ". Only someone who may edit " + (one ? "it" : "them")
                + " may use the stored credential. Ask the owner to move it into the secrets vault or a connection and give you or your agent "
                + "access to that, or duplicate the configuration (the copy comes without the credential), enter a credential of your own and "
                + "use the copy.";
    }

    private List<String> closedAmong(List<Reference> references) {
        List<String> closed = new ArrayList<>();
        Set<Reference> visited = new HashSet<>();
        for (Reference reference : references) {
            collectClosed(reference, visited, closed);
        }
        return closed.stream().distinct().sorted().toList();
    }

    private void collectClosed(Reference reference, Set<Reference> visited, List<String> closed) {
        if (!visited.add(reference)) {
            return;
        }
        Object document = read(reference);
        if (document == null) {
            return;
        }
        if (StoredCredentials.holdsLiteral(document) && !accessGuard.hasAccess(reference.id(), AccessLevel.EDIT)) {
            closed.add(describe(reference));
        }
        if (reference.followed()) {
            for (Reference next : referencesOf(document)) {
                collectClosed(next, visited, closed);
            }
        }
    }

    /**
     * The document {@code reference} names, or null when there is none: nothing is
     * run with a credential then, and whether it must exist is asked elsewhere.
     */
    private Object read(Reference reference) {
        IResourceStore<?> store = storeOf(reference.kind());
        try {
            Integer version = reference.version();
            if (version == null) {
                IResourceStore.IResourceId current = store.getCurrentResourceId(reference.id());
                if (current == null) {
                    return null;
                }
                version = current.getVersion();
            }
            return store.read(reference.id(), version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            throw unreadable(reference.kind().label, reference.id(), e);
        }
    }

    /** "Could not read it" is not "it stores nothing": fail closed. */
    private static ForbiddenException unreadable(String what, String id, Exception cause) {
        LOGGER.warnf("Could not read %s %s to check it for a stored credential: %s", what, sanitize(id), sanitize(cause.getMessage()));
        return new ForbiddenException("Access denied: a " + what + " this uses could not be read to check whether it stores a credential in plain "
                + "text. Try again once it can be read, or ask an administrator.");
    }

    private IResourceStore<?> storeOf(Kind kind) {
        return switch (kind) {
            case WORKFLOW -> workflowStore;
            case LLM -> llmStore;
            case API_CALLS -> apiCallsStore;
            case MCP_CALLS -> mcpCallsStore;
            case RAG -> ragStore;
            case PARSER -> parserStore;
        };
    }

    /**
     * Names the configuration only to somebody who may view it: one reached through
     * another's document is not theirs to learn about.
     */
    private String describe(Reference reference) {
        if (!accessGuard.hasAccess(reference.id(), AccessLevel.VIEW)) {
            return "a " + reference.kind().label + " you may not view";
        }
        String name = null;
        try {
            var descriptor = descriptorStore.readCurrentDescriptor(reference.id());
            name = descriptor == null ? null : descriptor.getName();
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            LOGGER.debugf("No name for %s: %s", sanitize(reference.id()), sanitize(e.getMessage()));
        }
        return reference.kind().label + (name == null || name.isBlank() ? " " : " '" + name + "' ") + reference.id();
    }

    /**
     * What {@code document} names that the engine runs with the credential stored
     * in it. Left out on purpose: dictionaries, rules, outputs and property setters
     * (their reads hide nothing); a parser named by a parser document (its semantic
     * fallback is never run from there); agents and groups (they are talked to, and
     * run under their own owner's deployment).
     */
    private static List<Reference> referencesOf(Object document) {
        List<Reference> references = new ArrayList<>();
        switch (document) {
            case AgentConfiguration agent -> {
                if (agent.getWorkflows() != null) {
                    agent.getWorkflows().forEach(uri -> add(Kind.WORKFLOW, uri, references));
                }
            }
            case WorkflowConfiguration workflow -> {
                if (workflow.getWorkflowSteps() != null) {
                    workflow.getWorkflowSteps().forEach(step -> addStep(step, references));
                }
            }
            case LlmConfiguration llm -> {
                if (llm.tasks() != null) {
                    llm.tasks().forEach(task -> addDocuments(task == null ? null : task.getDocuments(), references));
                }
            }
            case AgentGroupConfiguration group -> {
                if (group.getPhases() != null) {
                    group.getPhases().stream().filter(phase -> phase != null && phase.onApproved() != null && phase.onApproved().action() != null)
                            .forEach(phase -> add(Kind.API_CALLS, parse(phase.onApproved().action().uri()), references));
                }
            }
            case null, default -> {
                // names nothing that runs
            }
        }
        return references;
    }

    private static void addStep(WorkflowConfiguration.WorkflowStep step, List<Reference> references) {
        URI uri = step == null || step.getConfig() == null ? null : parse(step.getConfig().get("uri"));
        // The scheme is not looked at, because the engine resolves by host and id.
        Kind kind = uri == null || uri.getHost() == null ? null : switch (uri.getHost().toLowerCase(Locale.ROOT)) {
            case "ai.labs.llm" -> Kind.LLM;
            case "ai.labs.httpcalls", "ai.labs.apicalls" -> Kind.API_CALLS;
            case "ai.labs.mcpcalls" -> Kind.MCP_CALLS;
            case "ai.labs.rag" -> Kind.RAG;
            case "ai.labs.parser" -> Kind.PARSER;
            default -> null;
        };
        if (kind != null) {
            add(kind, uri, references);
        }
    }

    private static void addDocuments(DocumentsConfig documents, List<Reference> references) {
        if (documents == null) {
            return;
        }
        if (documents.getLarge() != null && documents.getLarge().getSummary() != null && documents.getLarge().getSummary().getLlm() != null) {
            try {
                SummaryModel.Reference model = SummaryModel.parse(documents.getLarge().getSummary().getLlm());
                references.add(new Reference(Kind.LLM, model.id(), model.version(), false));
            } catch (SummaryModel.Unusable e) {
                LOGGER.debugf("Not an LLM configuration reference: %s", sanitize(e.getMessage()));
            }
        }
        if (documents.getIndex() != null && documents.getIndex().getRag() != null) {
            try {
                DocumentIndexEligibility.Reference index = DocumentIndexEligibility.parseReference(documents.getIndex().getRag());
                references.add(new Reference(Kind.RAG, index.id(), index.version(), false));
            } catch (IllegalArgumentException e) {
                LOGGER.debugf("Not a RAG configuration reference: %s", sanitize(e.getMessage()));
            }
        }
    }

    private static URI parse(Object uri) {
        try {
            return uri == null ? null : URI.create(uri.toString().trim());
        } catch (IllegalArgumentException e) {
            return null; // the engine cannot load it either
        }
    }

    private static void add(Kind kind, URI uri, List<Reference> references) {
        IResourceStore.IResourceId id = uri == null ? null : RestUtilities.extractResourceId(uri);
        if (id != null && id.getId() != null) {
            // extractResourceId reports an absent version as 0
            references.add(new Reference(kind, id.getId(), id.getVersion() == null || id.getVersion() < 1 ? null : id.getVersion(), true));
        }
    }
}
