/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.bootstrap;

import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Provider;

import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The builder of every provider {@link LlmModule} registers, for tests. */
public final class RealModelBuilders {

    private static final Map<String, Provider<ILanguageModelBuilder>> ALL = create();

    private RealModelBuilders() {
    }

    public static Map<String, Provider<ILanguageModelBuilder>> all() {
        return ALL;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Map<String, Provider<ILanguageModelBuilder>> create() {
        Instance<ILanguageModelBuilder> instance = mock(Instance.class);
        when(instance.select(any(Class.class))).thenAnswer(call -> {
            Class<?> type = call.getArgument(0);
            Instance selected = mock(Instance.class);
            var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            Object builder = constructor.newInstance();
            when(selected.get()).thenReturn(builder);
            return selected;
        });
        LlmModule module = new LlmModule(new HashMap<>(), mock(Instance.class), instance);
        module.configure();
        Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
        module.getLanguageModelApiConnectorBuilders().forEach((type, provider) -> {
            ILanguageModelBuilder builder = provider.get();
            builders.put(type, () -> builder);
        });
        return Map.copyOf(builders);
    }
}
