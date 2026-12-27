/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.modules.apicalls.impl.ApiCallExecutor;
import ai.labs.eddi.modules.llm.impl.LlmTask;
import ai.labs.eddi.modules.templating.impl.CallerNamespaceResolver;
import ai.labs.eddi.modules.templating.impl.RuntimeTemplateEngineFactory;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import io.quarkus.qute.Engine;
import io.quarkus.qute.Expression;
import io.quarkus.qute.SectionBlock;
import io.quarkus.qute.SectionNode;
import io.quarkus.qute.Template;
import io.quarkus.qute.TemplateNode;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Finds the prompt snippets and global variables that texts name:
 * {@code {snippets.tone}}, {@code {vars.model ?: 'small'}}, {@code {#if
 * vars.beta}}, {@code ${vars:model}}. What reads them without saying which one,
 * such as all of them at once or by a computed name, is told apart.
 *
 * <p>
 * The template engine's own parser says what a text reads. An expression is
 * understood when it starts with the name of one entry of the template's data
 * and, for the snippets and the variables, goes on with the name of one of
 * them. Every other counts as one that does not say which. So does a path that
 * is not understood, a result stored under the name of the snippets or the
 * variables, and a text that puts a reference together instead of writing it.
 */
final class NamedValueReferences {

    private static final String VARS = "vars";
    private static final String SNIPPETS = "snippets";
    /** The data of a template as a whole, and the namespace that means it. */
    private static final String ALL_DATA = "this";
    private static final String DATA_NAMESPACE = "data";

    /** Names a template resolves on the map itself, not in it. */
    private static final Set<String> OF_THE_MAP = Set.of("keys", "keySet", "values", "entrySet", "size", "empty", "isEmpty", "get", "containsKey",
            "raw", "safe", ALL_DATA, "or", "orEmpty", "ifTruthy", "class", "getClass", "mappedKeys");
    private static final Set<String> BY_NAME = Set.of("get", "containsKey");

    /**
     * Namespaces that leave a reference as it is written, for a resolver that runs
     * after the render.
     */
    private static final Set<String> PASSED_ON = Set.of(VARS, "vault", "eddivault", "connection", "context", CallerNamespaceResolver.NAMESPACE);

    /**
     * Fields that say under which name something is put into the data; the id is an
     * LLM task's, whose answer goes by it when it has no other name.
     */
    private static final Set<String> ENTRY_NAMES = Set.of("id", "iterationObjectName", "responseObjectName", "responseHeaderObjectName",
            "responseMetadataObjectName");
    /** Fields with a path into the data that is written to. */
    private static final String TARGET_PATH = "toObjectPath";
    /** Fields with a path into the data, written without braces. */
    private static final Set<String> PATHS = Set.of("fromObjectPath", "valuePath", "pathToTargetArray");
    /** What is written once per element of {@code pathToTargetArray}. */
    private static final List<String> PER_ELEMENT = List.of("outputValue", "quickReplyValue", "quickReplyExpressions");

    private static final Pattern IN_A_PATH = Pattern.compile("(?:^|[+\\-])\\s*(vars|snippets)(?!\\w)");
    private static final Pattern PATH_NAME = Pattern.compile("\\.([\\w\\-]++)(?=\\s*\\z|[.\\[]|\\s*[+\\-])");
    private static final Pattern LITERAL_IN_A_PATH = Pattern.compile("'[^']*'");

    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\t\\n\\x0B\\f\\r]]");

    /** Stands for output that depends on the data, and for the edge of a block. */
    private static final char ANYTHING = '\0';
    /**
     * A reference in what a render puts out that is not written as one: its dollar
     * sign, or a part of {@code {vars:}, comes out of an expression.
     */
    private static final Pattern PUT_TOGETHER = Pattern
            .compile("[$\\x00]\\{(?:vars:|(?:v(?:a(?:rs?)?)?)?\\x00)");
    /**
     * A complete reference of any kind, also as {@code LlmTask} writes it before a
     * render.
     */
    private static final Pattern REFERENCE = Pattern
            .compile("\\$(?:\\{\\|)?\\{(?:vars|vault|eddivault|connection|context|caller):[^{}]*+}(?:\\|})?");
    /**
     * What a reference can be made of in a string of an expression, where functions
     * can change and join it.
     */
    private static final Pattern PIECE_OF_A_REFERENCE = Pattern.compile("vars:|\\{(?![}\"\\s])|\\\\u|%[^a-zA-Z%]*[cC]");

    /** One expression that is a named value and nothing else, or its default. */
    private static final Pattern WHOLE = Pattern.compile("(?<!\\\\)\\{(?:this\\.)?(vars|snippets)(?:\\.([\\w\\-]+)|\\[['\"]([^'\"\\]]+)['\"]])"
            + "(?:\\.raw|\\.safe)?(\\?\\?)?(?:\\s*\\?:\\s*(?:'([^'{}]*)'|\"([^\"{}]*)\"))?\\s*}");

    /** As many as the resolver follows. */
    private static final int MAX_NESTING = 8;
    private static final int MAX_FILLED_LENGTH = 64 * 1024;

    private static final Engine PARSER = RuntimeTemplateEngineFactory.buildForReading();

    private final Set<NamedValue> names = new TreeSet<>();
    private final ReadBudget budget;
    private String unnamed;

    private NamedValueReferences(ReadBudget budget) {
        this.budget = budget;
    }

    static NamedValueReferences in(Object document) {
        return in(document, new ReadBudget());
    }

    /**
     * What every text of a document names, keys included.
     *
     * @throws ChainUnreadableException
     *             when that is more than the budget allows
     */
    static NamedValueReferences in(Object document, ReadBudget budget) {
        NamedValueReferences found = new NamedValueReferences(budget);
        found.addAll(document);
        return found;
    }

    /**
     * What the value of a snippet or a variable names itself. A value is not
     * rendered as a template; only references to variables are still resolved in
     * it.
     */
    static Set<NamedValue> inValue(String value) {
        Set<NamedValue> found = new TreeSet<>();
        addReferences(value, found);
        return found;
    }

    /** As the resolver finds them, so nothing is read that it would not read. */
    private static void addReferences(String text, Set<NamedValue> found) {
        if (GlobalVariableResolver.containsReference(text)) {
            Matcher matcher = GlobalVariableResolver.VARS_PATTERN.matcher(text);
            while (matcher.find()) {
                found.add(NamedValue.variable(matcher.group(1), matcher.group(2)));
            }
        }
    }

    Set<NamedValue> names() {
        return names;
    }

    /** Whether something is read without saying which. */
    boolean unnamed() {
        return unnamed != null;
    }

    /** The first expression that does so, as it is written; null without one. */
    String unnamedIn() {
        return unnamed;
    }

    /**
     * A setting with the named values put in. What is computed from a value, or has
     * none, stays as it is written.
     */
    static String filled(String text, NamedValues values, ReadBudget budget) {
        if (!text.contains("{")) {
            return text;
        }
        String current = WHOLE.matcher(text).replaceAll(match -> {
            String key = match.group(2) == null ? match.group(3) : match.group(2);
            String value = values.of(VARS.equals(match.group(1)) ? NamedValue.variable(null, key) : NamedValue.snippet(key));
            if (value == null) {
                value = match.group(5) != null ? match.group(5) : match.group(6) != null ? match.group(6) : match.group(4) != null ? "" : null;
            }
            return put(value == null ? match.group() : value, budget);
        });
        for (int pass = 0; pass < MAX_NESTING && GlobalVariableResolver.containsReference(current); pass++) {
            String next = GlobalVariableResolver.VARS_PATTERN.matcher(current).replaceAll(match -> {
                String value = values.of(NamedValue.variable(match.group(1), match.group(2)));
                return put(value == null ? match.group() : value, budget);
            });
            if (next.equals(current) || next.length() > MAX_FILLED_LENGTH) {
                break;
            }
            current = next;
        }
        return current;
    }

    private static String put(String value, ReadBudget budget) {
        budget.load(value.length());
        return Matcher.quoteReplacement(value);
    }

    // --- Where the texts are ---

    private void addAll(Object node) {
        switch (node) {
            case Map<?, ?> map -> {
                map.forEach((key, value) -> {
                    addAll(String.valueOf(key));
                    addAll(value);
                    if (value instanceof String text) {
                        addField(String.valueOf(key), text);
                    }
                });
                addPerElement(map);
                addCalls(map);
            }
            case Collection<?> list -> list.forEach(this::addAll);
            case String text -> add(text);
            case null, default -> {
                // Holds no text.
            }
        }
    }

    private void addField(String field, String value) {
        if (PATHS.contains(field)) {
            addPath(value);
        } else if (TARGET_PATH.equals(field) && isAllOfThem(value.split("[.\\[]", 2)[0]) || ENTRY_NAMES.contains(field) && isAllOfThem(value)) {
            // What is then read as a variable is something else.
            refuse(field + ": " + value);
        }
    }

    private static boolean isAllOfThem(String name) {
        return VARS.equals(name.trim()) || SNIPPETS.equals(name.trim());
    }

    /**
     * Instructions that run once per element of a list: their fields are put
     * together to one template, in which each means more than alone
     * ({@code PrePostUtils}, {@code ForEachItems}).
     */
    private void addPerElement(Map<?, ?> map) {
        String filter = text(map, "templateFilterExpression", "");
        if (map.get("pathToTargetArray") == null && filter.isBlank()) {
            return;
        }
        String element = text(map, "iterationObjectName", "obj");
        String loop = "{#for " + element + " in " + text(map, "pathToTargetArray", "") + "}";
        if (!filter.isBlank()) {
            add("{#if " + filter.trim() + "}true{/if}");
        }
        for (String field : PER_ELEMENT) {
            addLoop(loop, filter, text(map, field, ""));
        }
        addLoop(loop, filter, "{" + element + "}");
    }

    private void addLoop(String loop, String filter, String body) {
        if (filter.isBlank()) {
            add(loop + body + "{/for}");
            return;
        }
        add(loop + "{#if " + filter + "}" + body + "{/if}{/for}");
        add(loop + "{#if " + filter + "}" + body + "{#else}{/if}{/for}");
        add(loop + "{#if " + element(loop) + "}" + body + "{/if}{/for}");
    }

    private static String element(String loop) {
        return loop.split(" ", 3)[1];
    }

    /** The address of an API call is its server and its path in one. */
    private void addCalls(Map<?, ?> map) {
        if (!(map.get("httpCalls") instanceof List<?> calls)) {
            return;
        }
        for (Object call : calls) {
            if (call instanceof Map<?, ?> entry && entry.get("request") instanceof Map<?, ?> request) {
                String address = ApiCallExecutor.targetDestination(text(map, "targetServerUrl", ""), text(request, "path", "")).trim();
                int host = ApiCallExecutor.authorityEnd(address);
                if (host > 0) {
                    add(address.substring(0, host));
                    add(address.substring(host));
                } else {
                    add(address);
                }
            }
        }
    }

    private static String text(Map<?, ?> map, String field, String otherwise) {
        return map.get(field) instanceof String text ? text : otherwise;
    }

    // --- What a text reads ---

    private void add(String text) {
        if (text.indexOf('{') < 0) {
            return;
        }
        String rendered = text.contains("\\") ? text.replace("\\{", "{").replace("\\}", "}") : text;
        addReferences(text, names);
        addReferences(rendered, names);
        addTemplate(text);
        // The settings of a model are rendered in this form.
        String escaped = LlmTask.escapeConfigReferenceMentions(text);
        if (!escaped.equals(text)) {
            addTemplate(escaped);
        }
    }

    private void addTemplate(String text) {
        if (!TemplatingEngine.containsTemplateExpression(text)) {
            return;
        }
        budget.parse(text);
        Template template;
        try {
            template = PARSER.parse(text);
        } catch (RuntimeException e) {
            // Not rendered either.
            return;
        } catch (StackOverflowError e) {
            refuse("{#if \u2026}{#if \u2026}{#if \u2026}");
            return;
        }
        try {
            template.getExpressions().forEach(expression -> add(expression, text));
            addOutput(template, text);
        } catch (StackOverflowError e) {
            refuse("{((\u2026))}");
        }
    }

    /**
     * What is resolved after the render is looked for in what a render puts out.
     */
    private void addOutput(Template template, String text) {
        StringBuilder output = new StringBuilder();
        addOutput(template.getRootNode(), text, output);
        String shown = output.toString();
        addReferences(shown, names);
        Matcher made = PUT_TOGETHER.matcher(REFERENCE.matcher(shown).replaceAll(" "));
        if (made.find()) {
            String from = shown.substring(shown.indexOf(made.group())).replace(ANYTHING, '\u2026');
            refuse(from.substring(0, Math.min(from.length(), 60)));
        }
    }

    private static void addOutput(SectionNode section, String text, StringBuilder output) {
        for (SectionBlock block : section.getBlocks()) {
            for (TemplateNode node : block.nodes) {
                if (node.isText()) {
                    output.append(node.asText().getValue());
                } else if (node.isSection()) {
                    output.append(ANYTHING);
                    addOutput(node.asSection(), text, output);
                    output.append(ANYTHING);
                } else if (node.isExpression() && isPassedOn(node.getExpressions().getFirst(), text)) {
                    output.append('{').append(node.getExpressions().getFirst().toOriginalString()).append('}');
                } else {
                    output.append(ANYTHING);
                }
            }
            output.append(ANYTHING);
        }
    }

    /** Whether it leaves the render exactly as it is written. */
    private static boolean isPassedOn(Expression expression, String text) {
        List<Expression.Part> parts = expression.getParts();
        return expression.hasNamespace() && PASSED_ON.contains(expression.getNamespace())
                && parts.stream().noneMatch(Expression.Part::isVirtualMethod)
                && parts.stream().skip(1).noneMatch(part -> OF_THE_MAP.contains(part.getName()))
                && text.contains("{" + expression.toOriginalString() + "}");
    }

    private void add(Expression expression, String text) {
        if (expression.isLiteral()) {
            if (expression.getLiteral() instanceof String string
                    && PIECE_OF_A_REFERENCE.matcher(REFERENCE.matcher(string).replaceAll(" ")).find()) {
                refuse("'" + string + "'");
            }
            return;
        }
        List<Expression.Part> parts = expression.getParts();
        for (Expression.Part part : parts) {
            if (part.isVirtualMethod()) {
                part.asVirtualMethod().getParameters().forEach(parameter -> add(parameter, text));
            }
        }
        String namespace = expression.getNamespace();
        boolean understood;
        if (namespace == null || DATA_NAMESPACE.equals(namespace)) {
            understood = isUnderstood(parts);
        } else if (PASSED_ON.contains(namespace)) {
            // A variable is then found as its resolver finds it.
            understood = isPassedOn(expression, text) && (!VARS.equals(namespace)
                    || GlobalVariableResolver.VARS_PATTERN.matcher("${" + expression.toOriginalString() + "}").matches());
        } else {
            // The others give what their parameters hold. With one the engine does not
            // have,
            // a text is not rendered at all.
            understood = true;
        }
        if (!understood) {
            refuse("{" + expression.toOriginalString() + "}");
        }
    }

    private boolean isUnderstood(List<Expression.Part> parts) {
        int at = 0;
        if (ALL_DATA.equals(nameOf(parts.getFirst())) && parts.size() > 1) {
            at = 1;
        }
        String root = nameOf(parts.get(at));
        // A colon: another namespace behind this one.
        if (root == null || root.indexOf(':') >= 0 || !parts.get(at).isVirtualMethod() && OF_THE_MAP.contains(root)) {
            return false;
        }
        if (!VARS.equals(root) && !SNIPPETS.equals(root) || isAsked(parts.get(at))) {
            return true;
        }
        if (parts.size() == at + 1) {
            return false;
        }
        Expression.Part second = parts.get(at + 1);
        String key = nameOf(second);
        if (key == null || !second.isVirtualMethod() && OF_THE_MAP.contains(key)) {
            return false;
        }
        names.add(VARS.equals(root) ? NamedValue.variable(null, key) : NamedValue.snippet(key));
        return true;
    }

    /** {@code containsKey('a')} tells whether there is one and gives nothing. */
    private static boolean isAsked(Expression.Part part) {
        return part.isVirtualMethod() && "containsKey".equals(part.getName());
    }

    /** The one entry a part names, by itself or as {@code get('a')}; else null. */
    private static String nameOf(Expression.Part part) {
        if (!part.isVirtualMethod()) {
            return part.getName();
        }
        List<Expression> parameters = part.asVirtualMethod().getParameters();
        return BY_NAME.contains(part.getName()) && parameters.size() == 1 && parameters.getFirst().isLiteral()
                && parameters.getFirst().getLiteral() instanceof String name
                        ? name
                        : null;
    }

    /** A path as {@code PathNavigator} reads it: {@code vars.a + ' ' + vars.b}. */
    private void addPath(String path) {
        if (path.isBlank()) {
            return;
        }
        String withoutLiterals = LITERAL_IN_A_PATH.matcher(path).replaceAll("''");
        if (!isUnderstood(withoutLiterals)) {
            refuse(path);
            return;
        }
        Matcher use = IN_A_PATH.matcher(withoutLiterals);
        while (use.find()) {
            Matcher name = PATH_NAME.matcher(withoutLiterals).region(use.end(), withoutLiterals.length());
            if (!name.lookingAt()) {
                refuse(path);
                continue;
            }
            // A hyphen belongs to the name: as a minus it gives nothing, since these values
            // are texts and PathNavigator subtracts numbers only.
            String key = name.group(1);
            names.add(VARS.equals(use.group(1)) ? NamedValue.variable(null, key) : NamedValue.snippet(key));
        }
    }

    /** Names between single dots, joined by plus and minus. */
    private static boolean isUnderstood(String path) {
        if (CONTROL.matcher(path).find() || path.replace("''", "").indexOf('\'') >= 0) {
            return false;
        }
        for (String operand : path.split("[+\\-]")) {
            if (operand.indexOf('.') >= 0 && Stream.of(operand.split("\\.", -1)).anyMatch(name -> name.isBlank() || name.startsWith("["))) {
                return false;
            }
        }
        return true;
    }

    private void refuse(String expression) {
        if (unnamed == null) {
            unnamed = NamedValue.shown(expression);
        }
    }
}
