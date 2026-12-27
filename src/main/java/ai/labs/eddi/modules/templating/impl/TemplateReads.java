/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.templating.impl;

import io.quarkus.qute.Expression;
import io.quarkus.qute.Parameter;
import io.quarkus.qute.SectionBlock;
import io.quarkus.qute.SectionNode;
import io.quarkus.qute.Template;
import io.quarkus.qute.TemplateNode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Which names of the template data a parsed template reads. Judged on what the
 * engine parsed, so on what it would render. Understands plain expressions,
 * {@code {#if}} and loops; whatever else a template holds counts as reading
 * something unknown.
 */
final class TemplateReads {

    /**
     * Render as they are written ({@link ReferencePassThroughNamespaceResolver}).
     */
    private static final Set<String> REFERENCES = Set.of("vars", "vault", "eddivault", "connection", CallerNamespaceResolver.NAMESPACE, "context");
    private static final Pattern PLAIN_REFERENCE = Pattern.compile("[A-Za-z]+:[A-Za-z0-9_./\\-]+");

    /** The template data as a whole. */
    private static final String ALL_DATA = "this";

    private static final Set<String> LOOPS = Set.of("for", "each");
    private static final String DEFAULT_ALIAS = "it";
    private static final Set<String> ITERATION_METADATA = Set.of("count", "index", "indexParity", "hasNext", "isLast", "isFirst", "odd", "isOdd",
            "even", "isEven");
    private static final String METADATA_PREFIX_OF_ALIAS = RuntimeTemplateEngineFactory.Settings.DEFAULT_ITERATION_METADATA_PREFIX;

    private final boolean metadataNamedByAlias;

    TemplateReads(String iterationMetadataPrefix) {
        this.metadataNamedByAlias = METADATA_PREFIX_OF_ALIAS.equals(iterationMetadataPrefix);
    }

    /** Whether {@code template} reads, or may read, a name not in {@code known}. */
    boolean otherThan(Set<String> known, Template template) {
        return !template.getParameterDeclarations().isEmpty() || nodes(template.getNodes(), known);
    }

    private boolean nodes(List<TemplateNode> nodes, Set<String> known) {
        for (TemplateNode node : nodes) {
            boolean other = switch (node.kind()) {
                case TEXT -> false;
                case EXPRESSION -> node.getExpressions().stream().anyMatch(expression -> expression(expression, known));
                case SECTION -> section(node.asSection(), known);
                default -> true;
            };
            if (other) {
                return true;
            }
        }
        return false;
    }

    private boolean section(SectionNode section, Set<String> known) {
        boolean loop = LOOPS.contains(section.getName());
        if (!loop && !"if".equals(section.getName())) {
            return true;
        }
        for (int i = 0; i < section.getBlocks().size(); i++) {
            SectionBlock block = section.getBlocks().get(i);
            if (block.expressions.values().stream().anyMatch(expression -> expression(expression, known))) {
                return true;
            }
            // The element is known in the loop's own block, not in its {#else}.
            if (nodes(block.nodes, loop && i == 0 ? withElement(known, block) : known)) {
                return true;
            }
        }
        return false;
    }

    private Set<String> withElement(Set<String> known, SectionBlock loop) {
        Set<String> names = new HashSet<>(known);
        String alias = loop.parameters.getOrDefault("alias", Parameter.EMPTY);
        if (Parameter.EMPTY.equals(alias)) {
            alias = DEFAULT_ALIAS;
        }
        names.add(alias);
        if (metadataNamedByAlias) {
            for (String name : ITERATION_METADATA) {
                names.add(alias + "_" + name);
            }
        }
        return names;
    }

    private static boolean expression(Expression expression, Set<String> known) {
        if (expression.isLiteral()) {
            return false;
        }
        for (Expression.Part part : expression.getParts()) {
            if (part.isVirtualMethod()
                    && part.asVirtualMethod().getParameters().stream().anyMatch(parameter -> expression(parameter, known))) {
                return true;
            }
        }
        if (expression.hasNamespace()) {
            return !REFERENCES.contains(expression.getNamespace()) || !PLAIN_REFERENCE.matcher(expression.toOriginalString()).matches();
        }
        Expression.Part root = expression.getParts().getFirst();
        return root.isVirtualMethod() || ALL_DATA.equals(root.getName()) || !known.contains(root.getName());
    }
}
