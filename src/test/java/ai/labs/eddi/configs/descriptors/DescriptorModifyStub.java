/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.descriptors;

import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;

import java.util.function.UnaryOperator;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/**
 * Makes a mocked {@link IDocumentDescriptorStore} apply the change
 * {@code modifyDescriptor} is given to what its {@code readDescriptor} answers,
 * as the real store does.
 */
public final class DescriptorModifyStub {

    private DescriptorModifyStub() {
    }

    public static void applyChanges(IDocumentDescriptorStore store) throws Exception {
        lenient().when(store.modifyDescriptor(any(), any(), any(), any())).thenAnswer(call -> {
            UnaryOperator<DocumentDescriptor> change = call.getArgument(2);
            return change.apply(store.readDescriptor(call.getArgument(0), call.getArgument(1)));
        });
    }
}
