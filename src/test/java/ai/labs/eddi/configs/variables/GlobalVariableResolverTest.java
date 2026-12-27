/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.variables;

import ai.labs.eddi.configs.variables.model.GlobalVariable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link GlobalVariableResolver} — regex resolution, tenant
 * scoping, caching, invalidation listeners, template data injection.
 */
class GlobalVariableResolverTest {

    private static final String DEFAULT = GlobalVariable.DEFAULT_TENANT;

    private IGlobalVariableStore store;
    private GlobalVariableResolver resolver;

    @BeforeEach
    void setUp() {
        store = mock(IGlobalVariableStore.class);
        resolver = new GlobalVariableResolver(store, 2);
        // Manually call init since @PostConstruct doesn't fire in unit tests
        resolver.init();
    }

    @Nested
    @DisplayName("references assembled by substitution")
    class AssembledReferences {

        @Test
        @DisplayName("a vault reference split across two variables is refused, not resolved")
        void splitAcrossVariables() {
            // Each half passes every write-time and deploy-time check on its own.
            when(store.getAll(DEFAULT)).thenReturn(Map.of("a", "${vau", "b", "lt:t.finance.0123abcd/openai}"));

            assertThrows(GlobalVariableResolver.AssembledReferenceException.class,
                    () -> resolver.resolveValue("${vars:a}${vars:b}"));
        }

        @Test
        @DisplayName("a reference completed by the text around a variable is refused")
        void completedByTheTemplate() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("k", "vault:t.finance.0123abcd/openai"));

            assertThrows(GlobalVariableResolver.AssembledReferenceException.class,
                    () -> resolver.resolveValue("Bearer ${${vars:k}}"));
        }

        @Test
        @DisplayName("a reference that is one variable's whole value still resolves, as before")
        void wholeReferenceInOneVariable() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("key", "${vault:openai}"));

            assertEquals("Bearer ${vault:openai}", resolver.resolveValue("Bearer ${vars:key}"));
        }

        @Test
        @DisplayName("a reference written in the configuration itself is untouched")
        void referenceInTheValueAsWritten() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("model", "gpt-x"));

            assertEquals("${vault:openai} gpt-x", resolver.resolveValue("${vault:openai} ${vars:model}"));
        }
    }

    @Nested
    @DisplayName("expandFully")
    class ExpandFully {

        @Test
        @DisplayName("a variable that multiplies itself stops at the length budget, still holding a reference")
        void expansionBombIsCapped() {
            // Four copies of itself per pass: 4^8 times the length after eight passes.
            when(store.getAll(DEFAULT)).thenReturn(Map.of("b", "${vars:b}${vars:b}${vars:b}${vars:b}"));

            String expanded = GlobalVariableResolver.expandFully(resolver, "${vars:b}");

            assertTrue(expanded.length() <= GlobalVariableResolver.MAX_EXPANDED_LENGTH, "length " + expanded.length());
            assertTrue(expanded.contains("${vars:b}"), "an unfinished expansion keeps its reference, so callers refuse it");
        }

        @Test
        @DisplayName("a single pass stops building at the budget, before the result is allocated")
        void singlePassStopsAtTheBudget() {
            // One pass: 100 references to a 1,000-character variable would build 100,000.
            when(store.getAll(DEFAULT)).thenReturn(Map.of("long", "x".repeat(1000)));
            String manyReferences = "${vars:long}".repeat(100);

            assertNull(resolver.resolveValueWithin(manyReferences, 10_000));
            assertEquals(100_000, resolver.resolveValue(manyReferences).length(), "the unbudgeted call is unchanged");
            assertEquals(manyReferences, GlobalVariableResolver.expandFully(resolver, manyReferences),
                    "expandFully keeps the reference rather than the over-long expansion");
        }

        @Test
        @DisplayName("budget boundaries: literal text counts, a result exactly at the budget is built (pins behaviour)")
        void budgetCountsLiteralText() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("k", "x"));

            assertNull(resolver.resolveValueWithin("p".repeat(2000) + "${vars:k}", 1000), "a long literal prefix counts");
            assertNull(resolver.resolveValueWithin("${vars:k}" + "t".repeat(2000), 1000), "so does the tail");
            assertEquals("abx", resolver.resolveValueWithin("ab${vars:k}", 3));
            assertEquals("ab${vars:missing}", resolver.resolveValueWithin("ab${vars:missing}", 17), "a missing variable stays as written");
            assertNull(resolver.resolveValueWithin("ab${vars:missing}", 16));
        }

        @Test
        @DisplayName("nested variables expand to the final value")
        void nestedVariablesExpand() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("outer", "${vars:inner}", "inner", "sk-final"));

            assertEquals("sk-final", GlobalVariableResolver.expandFully(resolver, "${vars:outer}"));
        }
    }

    @Nested
    @DisplayName("namesConnection")
    class NamesConnection {

        @Test
        @DisplayName("directly, in another tenant, through another variable, or padded past the length budget; a plain value or a secret does not")
        void whatAVariableStandsFor() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("mail", "${connection:personal-mail}", "outer", "${vars:mail}", "padded",
                    "${connection:personal-mail}" + " ".repeat(GlobalVariableResolver.MAX_EXPANDED_LENGTH), "base", "https://api.example",
                    "key", "${vault:key}"));
            when(store.getAll("team")).thenReturn(Map.of("mail", "${connection:team-mail}"));

            for (String naming : new String[]{"${vars:mail}", "${vars:default/mail}", "${vars:team/mail}", "${vars:outer}", "${vars:padded}"}) {
                assertTrue(resolver.namesConnection(naming), naming);
            }
            for (String other : new String[]{"${vars:base}", "${vars:key}", "${vars:missing}", "no variable"}) {
                assertFalse(resolver.namesConnection(other), other);
            }
        }

        @Test
        @DisplayName("a changed variable counts with its new value at once, and with the one it was expanded to before")
        void followsTheVariable() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("inner", "x", "outer", "${vars:inner}"));
            assertFalse(resolver.namesConnection("${vars:outer}"));

            when(store.getAll(DEFAULT)).thenReturn(Map.of("inner", "${connection:personal-mail}", "outer", "${vars:inner}"));
            resolver.invalidateLocal();
            assertEquals("${connection:personal-mail}", GlobalVariableResolver.expandFully(resolver, "${vars:outer}"));

            // What was bound a moment ago may still be used by the running turn.
            when(store.getAll(DEFAULT)).thenReturn(Map.of("inner", "x", "outer", "y"));
            resolver.invalidateLocal();
            assertTrue(resolver.namesConnection("${vars:outer}"));
            assertTrue(resolver.namesConnection("${vars:inner}"));
        }

        @Test
        @DisplayName("only the variables that supplied the connection are remembered, not the ones written beside them")
        void neighboursAreNotRemembered() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("prefix", "", "inner", "${connection:mail}", "auth", "${vars:inner}"));
            assertEquals("${connection:mail}", GlobalVariableResolver.expandFully(resolver, "${vars:prefix}${vars:auth}"));

            when(store.getAll(DEFAULT)).thenReturn(Map.of("prefix", "", "inner", "x", "auth", "x"));
            resolver.invalidateLocal();
            assertTrue(resolver.namesConnection("${vars:auth}"));
            assertTrue(resolver.namesConnection("${vars:inner}"));
            assertFalse(resolver.namesConnection("${vars:prefix}"));
        }

        @Test
        @DisplayName("up to 50 variables of a value are told apart; above that all of them are remembered")
        void manyVariables() {
            for (int count : new int[]{GlobalVariableResolver.MAX_ATTRIBUTED, GlobalVariableResolver.MAX_ATTRIBUTED + 1}) {
                Map<String, String> variables = new HashMap<>();
                StringBuilder value = new StringBuilder();
                for (int i = 0; i < count; i++) {
                    variables.put("v" + count + "-" + i, i == 0 ? "${connection:mail}" : "x");
                    // Named twice, counted once.
                    value.append("${vars:v").append(count).append('-').append(i).append("}${vars:default/v").append(count).append('-')
                            .append(i).append('}');
                }
                when(store.getAll(DEFAULT)).thenReturn(variables);
                resolver.invalidateLocal();
                GlobalVariableResolver.expandFully(resolver, value.toString());

                variables.replaceAll((key, held) -> "x");
                resolver.invalidateLocal();
                assertTrue(resolver.namesConnection("${vars:v" + count + "-0}"));
                assertEquals(count > GlobalVariableResolver.MAX_ATTRIBUTED, resolver.namesConnection("${vars:v" + count + "-1}"));
            }
        }

        @Test
        @DisplayName("a connection no variable supplies on its own marks every variable that took part")
        void suppliedTogether() {
            // Joining these is refused; should such a value come about all the same, for
            // one because a variable changed meanwhile, none of them is left out.
            when(store.getAll(DEFAULT)).thenReturn(Map.of("a", "${connection:", "b", "mail}", "c", "${connection:other}"));

            resolver.rememberConnectionVariables("${vars:a}${vars:b}", "${connection:mail}");
            assertTrue(resolver.namesConnection("${vars:a}"));
            assertTrue(resolver.namesConnection("${vars:b}"));

            // Nor when one of two connections is accounted for.
            when(store.getAll(DEFAULT)).thenReturn(Map.of("c", "${connection:other}", "d", "x"));
            resolver.invalidateLocal();
            resolver.rememberConnectionVariables("${vars:c}${vars:d}", "${connection:other}${connection:mail}");
            assertTrue(resolver.namesConnection("${vars:d}"));
        }
    }

    // ====================== Short Form (default tenant) ======================

    @Nested
    @DisplayName("Short form: ${vars:key}")
    class ShortForm {

        @Test
        void resolveSimple() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("default-model", "gpt-4.1"));
            assertEquals("gpt-4.1", resolver.resolveValue("${vars:default-model}"));
        }

        @Test
        void resolveMultiple() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("model", "gpt-4.1", "temp", "0.7"));
            assertEquals("model=gpt-4.1&temp=0.7",
                    resolver.resolveValue("model=${vars:model}&temp=${vars:temp}"));
        }

        @Test
        void resolveMissing() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of());
            assertEquals("${vars:missing}", resolver.resolveValue("${vars:missing}"),
                    "Missing variables should pass through unchanged");
        }

        @Test
        void resolveNullPassthrough() {
            assertNull(resolver.resolveValue(null));
        }

        @Test
        void resolveNoReferencePassthrough() {
            String plain = "just a plain string";
            assertSame(plain, resolver.resolveValue(plain));
            verifyNoInteractions(store);
        }

        @Test
        void resolveMixedWithText() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("host", "api.openai.com"));
            assertEquals("https://api.openai.com/v1/chat",
                    resolver.resolveValue("https://${vars:host}/v1/chat"));
        }

        @Test
        void resolveVariousKeyFormats() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of(
                    "model.name", "gpt-4",
                    "api-key", "sk-123",
                    "version_2", "v2"));

            assertEquals("gpt-4", resolver.resolveValue("${vars:model.name}"));
            assertEquals("sk-123", resolver.resolveValue("${vars:api-key}"));
            assertEquals("v2", resolver.resolveValue("${vars:version_2}"));
        }
    }

    // ====================== Full Form (explicit tenant) ======================

    @Nested
    @DisplayName("Full form: ${vars:tenantId/key}")
    class FullForm {

        @Test
        void resolveExplicitTenant() {
            when(store.getAll("tenant-a")).thenReturn(Map.of("model", "gpt-4.1"));
            assertEquals("gpt-4.1", resolver.resolveValue("${vars:tenant-a/model}"));
        }

        @Test
        void resolveExplicitTenantDoesNotUseContextTenant() {
            // Even when context is "tenant-b", explicit tenant wins
            when(store.getAll("tenant-a")).thenReturn(Map.of("key", "val-a"));
            assertEquals("val-a", resolver.resolveValue("${vars:tenant-a/key}", "tenant-b"));
            verify(store, never()).getAll("tenant-b");
        }

        @Test
        void resolveShortFormUsesContextTenant() {
            when(store.getAll("tenant-b")).thenReturn(Map.of("key", "val-b"));
            assertEquals("val-b", resolver.resolveValue("${vars:key}", "tenant-b"));
        }

        @Test
        void resolveMixedShortAndFullForm() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("global-key", "global-val"));
            when(store.getAll("t1")).thenReturn(Map.of("t1-key", "t1-val"));
            assertEquals("global-val,t1-val",
                    resolver.resolveValue("${vars:global-key},${vars:t1/t1-key}"));
        }

        @Test
        void resolveNullTenantIdDefaultsToDefault() {
            when(store.getAll(DEFAULT)).thenReturn(Map.of("key", "val"));
            assertEquals("val", resolver.resolveValue("${vars:key}", null),
                    "null tenantId should fall back to 'default'");
        }
    }

    // ====================== resolveAll ======================

    @Test
    void resolveAllMap() {
        when(store.getAll(DEFAULT)).thenReturn(Map.of("model", "gpt-4.1"));
        Map<String, String> input = new HashMap<>();
        input.put("type", "${vars:model}");
        input.put("plain", "no-change");

        Map<String, String> result = resolver.resolveAll(input);
        assertEquals("gpt-4.1", result.get("type"));
        assertEquals("no-change", result.get("plain"));
    }

    @Test
    void resolveAllWithTenant() {
        when(store.getAll("t1")).thenReturn(Map.of("model", "claude"));
        Map<String, String> input = new HashMap<>();
        input.put("type", "${vars:model}");

        Map<String, String> result = resolver.resolveAll(input, "t1");
        assertEquals("claude", result.get("type"));
    }

    @Test
    void resolveAllNullMap() {
        assertNull(resolver.resolveAll(null));
    }

    @Test
    void resolveAllEmptyMap() {
        Map<String, String> empty = Map.of();
        assertSame(empty, resolver.resolveAll(empty));
    }

    // ====================== Template Data ======================

    @Test
    void getTemplateData_defaultTenant() {
        when(store.getAll(DEFAULT)).thenReturn(Map.of("k1", "v1", "k2", "v2"));
        Map<String, Object> data = resolver.getTemplateData();
        assertEquals("v1", data.get("k1"));
        assertEquals("v2", data.get("k2"));
    }

    @Test
    void getTemplateData_explicitTenant() {
        when(store.getAll("t1")).thenReturn(Map.of("k1", "t1-v1"));
        Map<String, Object> data = resolver.getTemplateData("t1");
        assertEquals("t1-v1", data.get("k1"));
    }

    // ====================== Caching ======================

    @Test
    void cachingAvoidsDuplicateLoads() {
        when(store.getAll(DEFAULT)).thenReturn(Map.of("k", "v"));
        resolver.resolveValue("${vars:k}");
        resolver.resolveValue("${vars:k}");
        verify(store, times(1)).getAll(DEFAULT);
    }

    @Test
    void cachingIsPerTenant() {
        when(store.getAll(DEFAULT)).thenReturn(Map.of("k", "v-default"));
        when(store.getAll("t1")).thenReturn(Map.of("k", "v-t1"));

        assertEquals("v-default", resolver.resolveValue("${vars:k}"));
        assertEquals("v-t1", resolver.resolveValue("${vars:t1/k}"));
        verify(store, times(1)).getAll(DEFAULT);
        verify(store, times(1)).getAll("t1");
    }

    @Test
    void invalidateCacheForcesReload() {
        when(store.getAll(DEFAULT)).thenReturn(Map.of("k", "v1"));
        resolver.resolveValue("${vars:k}");

        when(store.getAll(DEFAULT)).thenReturn(Map.of("k", "v2"));
        resolver.invalidateCache();
        assertEquals("v2", resolver.resolveValue("${vars:k}"));
        verify(store, times(2)).getAll(DEFAULT);
    }

    // ====================== Listeners ======================

    @Test
    void invalidationListenerFires() {
        Runnable listener = mock(Runnable.class);
        resolver.registerInvalidationListener(listener);
        resolver.invalidateCache();
        verify(listener, times(1)).run();
    }

    @Test
    void invalidationListenerExceptionDoesNotPropagate() {
        Runnable badListener = mock(Runnable.class);
        doThrow(new RuntimeException("boom")).when(badListener).run();
        resolver.registerInvalidationListener(badListener);
        assertDoesNotThrow(() -> resolver.invalidateCache());
    }

    // ====================== Static Helpers ======================

    @Test
    void containsReference() {
        assertTrue(GlobalVariableResolver.containsReference("${vars:x}"));
        assertTrue(GlobalVariableResolver.containsReference("${vars:t/x}"));
        assertFalse(GlobalVariableResolver.containsReference("plain text"));
        assertFalse(GlobalVariableResolver.containsReference(null));
        assertFalse(GlobalVariableResolver.containsReference("${vault:x}"));
    }
    @Test
    @DisplayName("referencesIn answers what the ANY_REFERENCE regex answers")
    void referencesInMatchesTheRegex() {
        for (String value : new String[]{"a ${vault:x} b ${connection:y/z}", "${ab${cd:x}", "${:x}", "${vault:x", "${a:}${b:c}",
                "${1a:x} ${vars:t/k}", "$${vault:k}}"}) {
            var expected = new HashSet<String>();
            var matcher = GlobalVariableResolver.ANY_REFERENCE.matcher(value);
            while (matcher.find()) {
                expected.add(matcher.group());
            }
            assertEquals(expected, GlobalVariableResolver.referencesIn(value), value);
        }
    }

    @Test
    @DisplayName("many unterminated reference openers are scanned in linear time")
    void referencesInIsLinear() {
        String hostile = "${a:".repeat(200_000);
        long start = System.nanoTime();
        assertTrue(GlobalVariableResolver.referencesIn(hostile).isEmpty());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs < 2_000, "took " + elapsedMs + "ms");
    }

    @Test
    @DisplayName("explicitTenantReferences finds only the full-form references")
    void explicitTenantReferences() {
        assertEquals(Set.of("${vars:t1/k}"), GlobalVariableResolver.explicitTenantReferences("${vars:k} ${vars:t1/k} ${vault:t/x}"));
        assertTrue(GlobalVariableResolver.explicitTenantReferences(null).isEmpty());
    }
}
