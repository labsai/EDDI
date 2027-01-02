/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.secrets.CredentialPlacement;
import ai.labs.eddi.secrets.CredentialPlacement.DataUse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * {@link CredentialPlacement} for a header or query parameter that is still a
 * template. Two readings:
 * <ul>
 * <li><b>certain</b>: what is sent as data whatever the variables and template
 * data turn out to be. For a save, which must not refuse what run time
 * sends;</li>
 * <li><b>likely</b>: the same with variables expanded and every expression
 * taken for some value. For the inventories. A value with a section, or a
 * reference inside an expression, has no shape to judge and counts by its name
 * only.</li>
 * </ul>
 */
public final class TemplatePlacement {

    private static final String VARIABLE = "${vars:";

    private TemplatePlacement() {
    }

    static boolean dependsOnValue(String outline) {
        return outline.indexOf(TemplateOutline.VALUE) >= 0 || outline.contains(VARIABLE);
    }

    static List<DataUse> certainHeader(String name, String template, boolean model) {
        TemplateOutline outline = TemplateOutline.of(template);
        return outline.sections() || CredentialPlacement.isCredentialHeaderName(name) && dependsOnValue(outline.text())
                ? List.of()
                : CredentialPlacement.inHeader(name, outline.text(), !model);
    }

    static List<DataUse> certainQueryParam(String name, String template) {
        TemplateOutline outline = TemplateOutline.of(template);
        return outline.sections() || CredentialPlacement.isCredentialQueryName(name) && dependsOnValue(outline.text())
                ? List.of()
                : CredentialPlacement.inQueryParam(name, outline.text());
    }

    static List<DataUse> likelyHeader(String name, String template, UnaryOperator<String> expand, boolean model) {
        TemplateOutline outline = expanded(template, expand);
        return outline.sections() && CredentialPlacement.isCredentialHeaderName(name)
                ? branches(template, expand, value -> CredentialPlacement.inHeader(name, value, false))
                : CredentialPlacement.inHeader(name, rendered(outline), !model && outline.isAuthorsText());
    }

    static List<DataUse> likelyQueryParam(String name, String template, UnaryOperator<String> expand) {
        TemplateOutline outline = expanded(template, expand);
        return outline.sections() && CredentialPlacement.isCredentialQueryName(name)
                ? branches(template, expand, value -> CredentialPlacement.inQueryParam(name, value))
                : CredentialPlacement.inQueryParam(name, rendered(outline));
    }

    /**
     * What each branch of a credential's template would send as data: the reference
     * alone in one of them is the credential, with text beside it it is not.
     */
    private static List<DataUse> branches(String template, UnaryOperator<String> expand, Function<String, List<DataUse>> uses) {
        String expanded = expand.apply(template);
        return TemplateOutline.branches(expanded == null ? "" : expanded).stream()
                .flatMap(text -> uses.apply(text.replace(TemplateOutline.VALUE, 'x')).stream()).distinct().toList();
    }

    static TemplateOutline expanded(String template, UnaryOperator<String> expand) {
        String expanded = template == null ? null : expand.apply(template);
        return TemplateOutline.of(expanded == null ? "" : expanded);
    }

    /** The outline with every expression taken for some text. */
    static String rendered(TemplateOutline outline) {
        return outline.text().replace(TemplateOutline.VALUE, 'x');
    }

    /** {@link CredentialPlacement#inModelParameters}, as far as it is certain. */
    public static List<DataUse> certainInModel(Map<String, String> parameters) {
        List<DataUse> uses = new ArrayList<>();
        entries(parameters, CredentialPlacement.CUSTOM_HEADERS, UnaryOperator.identity())
                .forEach((name, value) -> uses.addAll(certainHeader(name, value, true)));
        entries(parameters, CredentialPlacement.CUSTOM_QUERY_PARAMS, UnaryOperator.identity())
                .forEach((name, value) -> uses.addAll(certainQueryParam(name, value)));
        return uses;
    }

    /** {@link CredentialPlacement#inModelParameters}, as it will likely be. */
    public static List<DataUse> likelyInModel(Map<String, String> parameters, UnaryOperator<String> expand) {
        List<DataUse> uses = new ArrayList<>();
        // A build expands the variables before it reads the JSON, and one may hold all
        // of it.
        entries(parameters, CredentialPlacement.CUSTOM_HEADERS, expand)
                .forEach((name, value) -> uses.addAll(likelyHeader(name, value, expand, true)));
        entries(parameters, CredentialPlacement.CUSTOM_QUERY_PARAMS, expand)
                .forEach((name, value) -> uses.addAll(likelyQueryParam(name, value, expand)));
        return uses;
    }

    /**
     * The entries whose name is no template. None when the parameter is not a JSON
     * object before it is rendered: then only run time can tell.
     */
    private static Map<String, String> entries(Map<String, String> parameters, String parameter, UnaryOperator<String> expand) {
        String configured = parameters == null ? null : parameters.get(parameter);
        String json = configured == null ? null : expand.apply(configured);
        Map<String, String> entries = json == null ? null : CredentialPlacement.jsonEntries(json);
        if (entries == null) {
            return Map.of();
        }
        entries.keySet().removeIf(name -> name.indexOf('{') >= 0);
        return entries;
    }
}
