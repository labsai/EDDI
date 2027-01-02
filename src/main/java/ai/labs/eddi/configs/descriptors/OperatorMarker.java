/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.descriptors;

import java.util.regex.Pattern;

/**
 * The marker in an agent descriptor's description by which the Manager
 * recognises a Platform Operator, and the rule that only an administrator may
 * write it.
 * <p>
 * A description is editable by every editor, so without the rule an editor
 * could plant an agent that the Manager's Operator page offers to an
 * administrator as an operator (M10). The {@code PATCH} on a descriptor refuses
 * the marker to anyone else; a create, a duplicate or an import keeps the
 * resource and drops the marker. The rule is decided by
 * {@code ResourceAccessGuard#mayWriteOperatorMarker()}: with authorization off,
 * everyone may write it.
 * <p>
 * The Manager itself writes the marker with the administrator's own
 * {@code PATCH} after the setup call ({@code markOperatorDescriptor} in the
 * file below).
 */
public final class OperatorMarker {

    /**
     * The same text as {@code OPERATOR_DESCRIPTOR_MARKER} in
     * {@code ui/manager/src/lib/api/operator-marker.ts}. {@code OperatorMarkerTest}
     * reads that file and fails when the two drift.
     */
    public static final String MARKER = "[eddi-platform-operator]";

    /** What a caller without the admin role is told. */
    public static final String REFUSAL = "The marker " + MARKER + " in a description is reserved: it identifies the Platform Operator, and only "
            + "eddi-admin may write it. Nothing was changed. Send the description without it.";

    /** What an import that dropped the marker says. */
    public static final String STRIPPED = "the reserved marker " + MARKER + " was removed from the agent's description: it identifies the "
            + "Platform Operator, and only eddi-admin may write it";

    /**
     * Broader than the Manager's exact, case-sensitive match on purpose: any case,
     * and whitespace inside the brackets.
     */
    private static final Pattern RESERVED = Pattern.compile("\\[\\s*eddi-platform-operator\\s*\\]",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS);

    private OperatorMarker() {
    }

    /** Whether {@code description} carries the marker or a near spelling of it. */
    public static boolean isIn(String description) {
        return description != null && RESERVED.matcher(description).find();
    }

    /**
     * {@code description} without the marker. Removing one from a nested spelling
     * can put another together; nobody writes that by accident, so such a
     * description is dropped whole rather than stripped again, which would take
     * quadratic time on a deep nesting.
     */
    public static String strip(String description) {
        if (!isIn(description)) {
            return description;
        }
        String stripped = RESERVED.matcher(description).replaceAll("").strip();
        return isIn(stripped) ? "" : stripped;
    }
}
