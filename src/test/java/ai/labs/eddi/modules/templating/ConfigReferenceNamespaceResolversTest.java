/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.templating;

import ai.labs.eddi.modules.templating.impl.CallerNamespaceResolver;
import ai.labs.eddi.modules.templating.impl.ConfigReferenceNamespaceResolvers;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Configuration references resolved after templating — vault, legacy vault,
 * connection, global variable — survive the real Qute engine verbatim. Every
 * {@code ApiCallExecutor} suite stubs templating out, which is how all four
 * shipped failing with "No namespace resolver found".
 */
class ConfigReferenceNamespaceResolversTest {

    private ITemplatingEngine engine;

    @BeforeEach
    void setUp() {
        // Mirrors production: Quarkus registers every NamespaceResolver bean.
        engine = new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false)
                .addNamespaceResolver(new CallerNamespaceResolver())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Vault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.LegacyVault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Connection())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.GlobalVariable())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.SecretContext())
                .build());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer ${vault:api-key}", "Bearer ${vault:acme/api-key}", "Bearer ${eddivault:api-key}", "${connection:jira}",
            "https://${vars:graphqlHost}/graphql", "Bearer ${caller:token}"})
    @DisplayName("each configuration reference survives templating verbatim")
    void passesThrough(String template) throws Exception {
        assertEquals(template, engine.processTemplate(template, Map.of()));
    }

    /**
     * L14 of the 2027-01-01 security review: everything after the first dot was
     * read as a property of the reference, which rendered as {@code "Bearer $"}.
     * The setup wizard's own key names contain dots.
     */
    @ParameterizedTest
    @ValueSource(strings = {"Bearer ${vault:a3.dot.key}", "${vault:setup.demo.1798819998563-edb80bbe.apiKey}", "${vault:acme/team.api-key}",
            "${vault:my.tenant/a_b.c-d}", "${vault:1abc.2nd}", "${vault:2027.01}", "${vault:123}", "Bearer ${vault:a.b}x",
            "${vault:a.b}${vault:c.d}", "${vault:a.raw}", "${vault:a.size.length.class}", "${vault:a.or.this.orEmpty}", "${eddivault:a.b.c}",
            "${connection:crm.prod}", "https://${vars:graphql.host}/graphql", "${vars:acme/graphql.host}", "${context:session.token}",
            "{\"k\":\"${vault:a.b}\"}"})
    @DisplayName("a dotted name survives templating verbatim, whatever its segments are called")
    void dottedNamesPassThrough(String template) throws Exception {
        assertEquals(template, engine.processTemplate(template, Map.of("vault", Map.of("a", Map.of("b", "leaked")))));
    }

    @Test
    @DisplayName("a name longer than any key is not assembled segment by segment without end")
    void dottedNameIsBounded() {
        String template = "${vault:" + "a.".repeat(2_000) + "a}";
        assertThrows(ITemplatingEngine.TemplateEngineException.class, () -> engine.processTemplate(template, Map.of()));
    }

    @Test
    @DisplayName("a reference still works inside an expression")
    void referenceInsideAnExpression() throws Exception {
        assertEquals("${vault:a.b}", engine.processTemplate("${vault:a.b ?: 'none'}", Map.of()));
        assertEquals("${vault:a.b}", engine.processTemplate("{#if properties.on}${vault:a.b}{/if}", Map.of("properties", Map.of("on", true))));
    }

    @Test
    @DisplayName("a name Qute cannot hand back as written is not turned into another configured one unnoticed")
    void emptySegmentsAreNotVerbatim() throws Exception {
        // ConfigReferenceGuard refuses a call whose rendered reference the
        // configuration
        // does not hold; this pins that the two differ, so the guard has something to
        // see.
        assertEquals("${vault:a.b}", engine.processTemplate("${vault:a..b}", Map.of()));
    }

    @Test
    @DisplayName("a reference alongside ordinary expressions still templates the expressions")
    void coexistsWithExpressions() throws Exception {
        var data = Map.<String, Object>of("properties", Map.of("tenant", "acme"));
        assertEquals("{\"tenant\":\"acme\",\"key\":\"${vault:api-key}\"}",
                engine.processTemplate("{\"tenant\":\"{properties.tenant}\",\"key\":\"${vault:api-key}\"}", data));
    }

    @Test
    @DisplayName("the resolver emits the placeholder, never a value from the data model")
    void neverEmitsAValue() throws Exception {
        var data = Map.<String, Object>of("vault", Map.of("api-key", "leaked-secret"));
        String result = engine.processTemplate("Bearer ${vault:api-key}", data);
        assertEquals("Bearer ${vault:api-key}", result);
        assertFalse(result.contains("leaked-secret"));
    }

    @Test
    @DisplayName("{vars.name} data access is unaffected by the vars namespace")
    void varsDataAccessUnaffected() throws Exception {
        var data = Map.<String, Object>of("vars", Map.of("model", "gpt"));
        assertEquals("gpt", engine.processTemplate("{vars.model}", data));
    }
}
