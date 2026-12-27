/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import java.util.Set;

/**
 * What the template expressions of a configured request value read, judged from
 * the configuration alone. Not a template parser: whatever it does not
 * recognise counts as conversation data, so a mistake costs a cache hit and
 * never shares a result.
 */
final class ConfiguredTemplates {

    /** {@code ${…}} references: resolved after templating, no expressions. */
    private static final String[] REFERENCES = {"vars:", "vault:", "eddivault:", "connection:", "caller:", "context:"};

    /**
     * Words of a template tag that name no value. {@code vars} is configuration.
     */
    private static final Set<String> NO_DATA = Set.of("vars", "if", "else", "is", "for", "each", "in", "and", "or", "eq", "ne", "gt", "ge", "lt",
            "le", "true", "false", "null");

    private ConfiguredTemplates() {
    }

    /**
     * Whether {@code template} reads anything but {@code {vars.…}} and the call's
     * own {@code arguments}, i.e. something of the conversation it runs in.
     */
    static boolean readConversationData(String template, Set<String> arguments) {
        if (template == null) {
            return false;
        }
        int from = 0;
        while (true) {
            int open = template.indexOf('{', from);
            if (open < 0) {
                return false;
            }
            int body = open + 1;
            if (open > 0 && template.charAt(open - 1) == '$' && startsReference(template, body)) {
                int close = template.indexOf('}', body);
                if (close < 0 || template.substring(body, close).indexOf('{') >= 0) {
                    return true;
                }
                from = close + 1;
                continue;
            }
            char first = body < template.length() ? template.charAt(body) : ' ';
            if (first == '!' || first == '|') {
                // A comment or unparsed text, up to its own end mark.
                int close = template.indexOf(first + "}", body + 1);
                if (close < 0) {
                    return true;
                }
                from = close + 2;
                continue;
            }
            if (first != '#' && first != '/' && first != '@' && !Character.isLetterOrDigit(first) && first != '_') {
                // Not an expression, e.g. a JSON object.
                from = body;
                continue;
            }
            int close = endOfTag(template, body);
            if (close < 0 || first != '/' && namesOther(template.substring(body, close), arguments)) {
                return true;
            }
            from = close + 1;
        }
    }

    private static boolean startsReference(String template, int at) {
        for (String reference : REFERENCES) {
            if (template.startsWith(reference, at)) {
                return true;
            }
        }
        return false;
    }

    /** The closing brace of a tag, outside string literals; {@code -1}: none. */
    private static int endOfTag(String template, int from) {
        char quote = 0;
        for (int i = from; i < template.length(); i++) {
            char c = template.charAt(i);
            if (quote != 0) {
                quote = c == quote ? 0 : quote;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '}') {
                return i;
            }
        }
        return -1;
    }

    /**
     * Whether a tag names a value that is neither an argument nor configuration.
     * What follows a dot is a property or method of the value before it.
     */
    private static boolean namesOther(String tag, Set<String> arguments) {
        char quote = 0;
        int i = 0;
        while (i < tag.length()) {
            char c = tag.charAt(i);
            if (quote != 0) {
                quote = c == quote ? 0 : quote;
                i++;
            } else if (c == '"' || c == '\'') {
                quote = c;
                i++;
            } else if (isNamePart(c)) {
                int start = i;
                while (i < tag.length() && isNamePart(tag.charAt(i))) {
                    i++;
                }
                String name = tag.substring(start, i);
                boolean member = start > 0 && tag.charAt(start - 1) == '.';
                if (!member && !NO_DATA.contains(name) && !arguments.contains(name) && !name.chars().allMatch(Character::isDigit)) {
                    return true;
                }
            } else {
                i++;
            }
        }
        return false;
    }

    private static boolean isNamePart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '$';
    }
}
