/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.exception;

import ai.labs.eddi.configs.rest.StrictConfigurationParser;
import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.exc.InvalidTypeIdException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.exc.ValueInstantiationException;

import java.util.List;

/**
 * {@link JsonBodyErrors} for the exceptions Jackson 3 throws.
 * <p>
 * Since Quarkus 4 the REST layer reads request bodies with Jackson 3, so a bad
 * body fails with a {@code tools.jackson} exception, which the Jackson 2 types
 * in {@link JsonBodyErrors} do not match. This mirrors that class case by case
 * and word for word, so the sender gets the same message whichever Jackson read
 * the body. The two stay separate classes because both libraries use the same
 * simple names.
 */
final class Jackson3BodyErrors {

    private Jackson3BodyErrors() {
    }

    static String describe(JacksonException e) {
        if (e instanceof DatabindException && !(e instanceof MismatchedInputException) && e.getCause() instanceof JacksonException cause
                && cause != e) {
            return describe(cause);
        }
        if (e instanceof ValueInstantiationException instantiation && instantiation.getType() != null
                && instantiation.getType().isEnumType() && instantiation.getCause() instanceof IllegalArgumentException) {
            // An enum's own creator refused the value (a JSON spelling it does not
            // know): name the field and the accepted values, never the creator's text.
            String path = jsonPath(instantiation.getPath(), instantiation.getPath().size());
            return "Cannot read the request body" + (path.isEmpty() ? "" : " at " + path) + ": "
                    + StrictConfigurationParser.expected(instantiation.getType().getRawClass()) + ".";
        }
        if (e instanceof StreamConstraintsException) {
            return "The request body exceeds the JSON parser's limits (nesting depth, document size, "
                    + "or the length of a single number or string).";
        }
        if (e instanceof UnrecognizedPropertyException unknown) {
            String path = jsonPath(unknown.getPath(), unknown.getPath().size());
            return "Unknown field '" + unknown.getPropertyName() + "'" + (path.isEmpty() ? "" : " at " + path) + ".";
        }
        if (e instanceof InvalidTypeIdException typeId) {
            String path = jsonPath(typeId.getPath(), typeId.getPath().size());
            return "Cannot read the request body" + (path.isEmpty() ? "" : " at " + path) + ": "
                    + (typeId.getTypeId() == null || typeId.getTypeId().isBlank()
                            ? "expected an object with a 'type' field."
                            : "'" + typeId.getTypeId() + "' is not a known 'type'.");
        }
        if (e instanceof MismatchedInputException mismatch) {
            String path = jsonPath(mismatch.getPath(), mismatch.getPath().size());
            if (path.isEmpty() && mismatch.getMessage() != null && mismatch.getMessage().startsWith("No content to map")) {
                return "The request body is empty; a JSON document is required.";
            }
            return "Cannot read the request body" + (path.isEmpty() ? "" : " at " + path) + ": "
                    + StrictConfigurationParser.expected(mismatch.getTargetType()) + ".";
        }
        if (e instanceof StreamReadException syntax) {
            TokenStreamLocation location = syntax.getLocation();
            String where = location != null && location.getLineNr() > 0
                    ? " at line " + location.getLineNr() + ", column " + location.getColumnNr()
                    : "";
            String detail = syntax.getOriginalMessage();
            return "The request body is not valid JSON" + where + (detail != null && !detail.isBlank() ? ": " + firstLine(detail) : ".");
        }
        return "The request body could not be read as JSON.";
    }

    /**
     * The path to the failing value, rendered as
     * {@code StrictConfigurationParser.jsonPath} renders Jackson 2's:
     * {@code a.b[2].c}.
     */
    static String jsonPath(List<JacksonException.Reference> references, int depth) {
        var path = new StringBuilder();
        for (JacksonException.Reference reference : references.subList(0, Math.max(0, Math.min(depth, references.size())))) {
            if (reference.getPropertyName() != null) {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(reference.getPropertyName());
            } else if (reference.getIndex() >= 0) {
                path.append('[').append(reference.getIndex()).append(']');
            }
        }
        return path.toString();
    }

    private static String firstLine(String text) {
        int newline = text.indexOf('\n');
        String line = newline >= 0 ? text.substring(0, newline) : text;
        for (String noise : new String[]{" (for ", " (start marker at "}) {
            int source = line.indexOf(noise);
            if (source > 0) {
                line = line.substring(0, source);
            }
        }
        return line.length() > 200 ? line.substring(0, 200) + "…" : line;
    }
}
