/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.Method;
import java.util.regex.Pattern;

import org.eclipse.microprofile.openapi.annotations.Operation;
import org.junit.jupiter.api.Test;

/**
 * The Platform Operator builds its API-call descriptions from these operation
 * descriptions and renders them as templates, so an unquoted brace expression
 * such as {@code {items: [...]}} fails the deploy-time compatibility check.
 */
class IRestChannelIntegrationStoreDescriptionsTest {

    private static final Pattern UNQUOTED_OBJECT = Pattern.compile("\\{\\s*[A-Za-z_]+\\s*[,:]");

    @Test
    void operationDescriptionsHaveNoUnquotedObjectNotation() {
        for (Method method : IRestChannelIntegrationStore.class.getDeclaredMethods()) {
            Operation operation = method.getAnnotation(Operation.class);
            if (operation == null) {
                continue;
            }
            assertFalse(UNQUOTED_OBJECT.matcher(operation.description()).find(),
                    method.getName() + " description holds an unquoted {key: ...} that does not parse as a template");
        }
    }
}
