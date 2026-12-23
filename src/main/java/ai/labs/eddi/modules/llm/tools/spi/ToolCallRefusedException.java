/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.spi;

/**
 * Thrown by a {@link ToolRequestResolver} for a call that is certain to be
 * refused when it runs, so the tool loop refuses it before a person is asked to
 * approve it (as for a credential reference from conversation data). The
 * message goes back to the model as the tool result: it must name the rule,
 * never a value the request carried.
 */
public class ToolCallRefusedException extends RuntimeException {

    public ToolCallRefusedException(String message) {
        super(message);
    }
}
