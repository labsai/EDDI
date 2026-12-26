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
        Map<String, Map<?, ?>> read = new HashMap<>();
        read.put(Read.SNIPPETS, templateData.get("snippets") instanceof Map<?, ?> map ? map : Map.of());
        read.put(GlobalVariable.DEFAULT_TENANT, templateData.get("vars") instanceof Map<?, ?> map ? map : Map.of());
        return new Read(agentId, read);
    }

    private final class Read implements NamedValues {

        /** No tenant's name: those have no space. */
        private static final String SNIPPETS = "the snippets";

        private final String agentId;
        /** The snippets, and the variables by tenant. */
        private final Map<String, Map<?, ?>> read;

        private Read(String agentId, Map<String, Map<?, ?>> read) {
            this.agentId = agentId;
            this.read = read;
        }

        @Override
        public String of(NamedValue name) {
            Map<?, ?> values = name.kind() == Kind.SNIPPET
                    ? once(SNIPPETS, () -> snippets.getForAgent(agentId))
                    : once(name.tenant(), () -> variables.getTemplateData(name.tenant()));
            Object value = values.get(name.key());
            return value == null ? null : value.toString();
        }

        private Map<?, ?> once(String source, Supplier<Map<String, Object>> service) {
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
