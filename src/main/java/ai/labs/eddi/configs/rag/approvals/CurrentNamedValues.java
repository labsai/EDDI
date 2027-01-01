/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.rag.approvals.NamedValue.Kind;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.variables.model.GlobalVariable;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.modules.llm.impl.PromptSnippetService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The prompt snippets and global variables an agent renders, from the services
 * and caches every render reads: nothing is kept here.
 */
@ApplicationScoped
public class CurrentNamedValues {

    private final PromptSnippetService snippets;
    private final GlobalVariableResolver variables;

    @Inject
    public CurrentNamedValues(PromptSnippetService snippets, GlobalVariableResolver variables) {
        this.snippets = snippets;
        this.variables = variables;
    }

    /** As a render started now would see them. Each source is read at most once. */
    public NamedValues forAgent(String agentId) {
        return new Read(agentId, new HashMap<>());
    }

    /**
     * As a render that already happened saw them.
     *
     * @param templateData
     *            what it was given: {@code snippets} and {@code vars}
     */
    public NamedValues rendered(String agentId, Map<String, Object> templateData) {
        Map<Source, Map<?, ?>> read = new HashMap<>();
        read.put(new Source(Kind.SNIPPET, null), templateData.get("snippets") instanceof Map<?, ?> map ? map : Map.of());
        read.put(new Source(Kind.VARIABLE, GlobalVariable.DEFAULT_TENANT), templateData.get("vars") instanceof Map<?, ?> map ? map : Map.of());
        return new Read(agentId, read);
    }

    /** The snippets, or the variables of one tenant. */
    private record Source(Kind kind, String tenant) {
    }

    private final class Read implements NamedValues {

        private final String agentId;
        private final Map<Source, Map<?, ?>> read;

        private Read(String agentId, Map<Source, Map<?, ?>> read) {
            this.agentId = agentId;
            this.read = read;
        }

        @Override
        public String of(NamedValue name) {
            Map<?, ?> values = once(new Source(name.kind(), name.tenant()),
                    () -> name.kind() == Kind.SNIPPET ? snippets.getForAgent(agentId) : variables.getTemplateData(name.tenant()));
            Object value = values.get(name.key());
            return value == null ? null : value.toString();
        }

        private Map<?, ?> once(Source source, Supplier<Map<String, Object>> service) {
            return read.computeIfAbsent(source, key -> {
                try {
                    return service.get();
                } catch (RuntimeException e) {
                    throw new ChainUnreadableException("its prompt snippets or global variables could not be read",
                            new IResourceStore.ResourceStoreException(e.getMessage(), e));
                }
            });
        }
    }
}
