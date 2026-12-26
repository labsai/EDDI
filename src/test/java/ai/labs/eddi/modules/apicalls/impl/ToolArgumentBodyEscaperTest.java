/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.modules.templating.impl.ConfigReferenceNamespaceResolvers;
import ai.labs.eddi.modules.templating.impl.RuntimeTemplateEngineFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.qute.Engine;
import io.quarkus.qute.NamespaceResolver;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pieces of {@link ToolArgumentBodyEscaper}: the template analysis, the
 * escaped data, the structural check and the canonical bare values. The end-to-
 * end property through the real request path is
 * {@code ToolArgumentInjectionTest}.
 */
class ToolArgumentBodyEscaperTest {

    private static final Engine QUTE = Engine.builder().addDefaults().build();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ToolArgumentBodyEscaper.Renderer RENDER = (template, data) -> QUTE.parse(template).data(data).render();

    @Test
    void jsonMediaTypes() {
        assertTrue(ToolArgumentBodyEscaper.isJsonContentType("application/json"));
        assertTrue(ToolArgumentBodyEscaper.isJsonContentType("Application/JSON; charset=utf-8"));
        assertTrue(ToolArgumentBodyEscaper.isJsonContentType("application/problem+json"));
        assertTrue(ToolArgumentBodyEscaper.isJsonContentType("text/json"));
        assertFalse(ToolArgumentBodyEscaper.isJsonContentType("text/plain"));
        assertFalse(ToolArgumentBodyEscaper.isJsonContentType("application/x-ndjson"));
        assertFalse(ToolArgumentBodyEscaper.isJsonContentType("multipart/related; type=\"application/json\""));
        assertFalse(ToolArgumentBodyEscaper.isJsonContentType(null));
    }

    // ------------------------------------------------------------ analysis

    @Test
    void onlyAPlainBareArgumentIsRewrittenAndJsonExpressionsReadTheRawValue() {
        var analysis = ToolArgumentBodyEscaper.analyse("{\"a\":{x},\"b\":\"{x}\",\"c\":{x ?: 0},\"d\":{json:serialize(x.y)},\"e\":{data:x}}",
                Set.of("x"));
        assertEquals("{\"a\":{eddiJsonVal_x},\"b\":\"{x}\",\"c\":{x ?: 0},\"d\":{json:serialize(eddiJsonRaw_x.y)},\"e\":{eddiJsonVal_x}}",
                analysis.rewritten());
        assertEquals(Set.of("x"), analysis.bare());
        assertEquals(Set.of("x"), analysis.raw());
        assertTrue(analysis.mentions());
    }

    @Test
    void anAliasShadowingAnArgumentIsNotRedirected() {
        var analysis = ToolArgumentBodyEscaper.analyse("[{#for it in properties.list}{it}{/for}]", Set.of("it"));
        assertEquals("[{#for it in properties.list}{it}{/for}]", analysis.rewritten(), "the loop alias reads the loop, not the argument");
        assertTrue(analysis.mentions(), "fails closed: the name occurs, so the guarded render runs (it rewrites nothing)");
        assertTrue(ToolArgumentBodyEscaper.analyse("{#with meta}{x}{/with}", Set.of("x")).bare().isEmpty(), "a with-scope may resolve x");
    }

    @Test
    void commentsUnparsedBlocksAndBraceEscapesDoNotFlipTheStringState() {
        assertEquals(Set.of(), ToolArgumentBodyEscaper.analyse("{! say \"hi !}{\"a\":\"{x}\"}", Set.of("x")).bare(),
                "a quote inside a comment is not JSON");
        assertEquals(Set.of(), ToolArgumentBodyEscaper.analyse("{\"a\":1,{|\"x\":\"|}{x}\"}", Set.of("x")).bare(),
                "a quote inside an unparsed block is JSON");
        var escaped = ToolArgumentBodyEscaper.analyse("{\"a\":\\{x},\"b\":{x}}", Set.of("x"));
        assertEquals("{\"a\":\\{x},\"b\":{eddiJsonVal_x}}", escaped.rewritten(), "\\{ is literal text, never rewritten");
        assertEquals("{\"a\":\"say \\\"hi\\\" {x}\"}", ToolArgumentBodyEscaper.analyse("{\"a\":\"say \\\"hi\\\" {x}\"}", Set.of("x")).rewritten());
    }

    @Test
    void aBodyThatNeverNamesAnArgumentIsNotAMention() throws Exception {
        assertFalse(ToolArgumentBodyEscaper.analyse("{\"title\":\"{properties.name}\"}", Set.of("name")).mentions(),
                "a property after a dot is not the argument");
        // A body that names no argument renders exactly as configured, raw data and
        // all.
        var plain = guard("{\"title\":\"{properties.name}\"}", Set.of("name"));
        assertEquals("{\"title\":\"a\"b\"}", plain.renderBody(Map.of("name", "x", "properties", Map.of("name", "a\"b")), RENDER));
        // The name as a JSON key counts (fail closed), and the author data still
        // renders.
        var keyed = guard("{\"name\":\"{properties.name}\"}", Set.of("name"));
        assertTrue(ToolArgumentBodyEscaper.analyse("{\"name\":\"{properties.name}\"}", Set.of("name")).mentions());
        assertEquals("{\"name\":\"ab\"}", keyed.renderBody(Map.of("name", "x", "properties", Map.of("name", "ab")), RENDER));
        assertTrue(ToolArgumentBodyEscaper.analyse("{\"q\":\"{#let v=name}{v}{/let}\"}", Set.of("name")).mentions());
        assertTrue(ToolArgumentBodyEscaper.analyse("{\"q\":\"{str:concat(name, 'x')}\"}", Set.of("name")).mentions());
    }

    @Test
    void deployTimeFindingsNameTheConstructNotTheValue() {
        List<String> findings = ToolArgumentBodyEscaper.deployTimeFindings(
                "{\"ids\":[{id ?: 0}],\"v\":{#let v=name}{v}{/let},\"plain\":{id},\"s\":\"{name}\"}", Set.of("id", "name"));
        assertEquals(2, findings.size(), findings.toString());
        assertTrue(findings.get(0).contains("{id ?: 0}"), findings.toString());
        assertTrue(findings.get(1).contains("{#let v=name}") && findings.get(1).contains("{v}"), findings.toString());
        assertTrue(ToolArgumentBodyEscaper.deployTimeFindings("{\"a\":{x},\"b\":\"{x.y}\"}", Set.of("x")).isEmpty());
        assertTrue(ToolArgumentBodyEscaper.deployTimeFindings("{requestBody}", Set.of("requestBody")).isEmpty());
    }

    @Test
    void anArgumentExpressionIsOneRootedAtAnArgument() {
        assertTrue(ToolArgumentBodyEscaper.isArgumentExpression("{name}", Set.of("name")));
        assertTrue(ToolArgumentBodyEscaper.isArgumentExpression("{name.first}", Set.of("name")));
        assertTrue(ToolArgumentBodyEscaper.isArgumentExpression("{data:name}", Set.of("name")));
        assertFalse(ToolArgumentBodyEscaper.isArgumentExpression("{properties.name}", Set.of("name")));
        assertFalse(ToolArgumentBodyEscaper.isArgumentExpression("{names}", Set.of("name")));
    }

    // ------------------------------------------------------------ escaped data

    @Test
    void mapKeysAndTheTextOfContainersAreEscaped() throws Exception {
        Map<String, Object> meta = new LinkedHashMap<>();
        String key = "x\",\"admin\":true,\"y\":\"";
        meta.put(key, "1");
        Object escaped = ToolArgumentBodyEscaper.escapeLeaves(meta);
        // Printed inside a string literal, the map is its own JSON as text.
        assertEquals(JSON.writeValueAsString(meta), JSON.readTree("\"" + escaped + "\"").asText());
        assertTrue(((Map<?, ?>) escaped).containsKey(ToolArgumentBodyEscaper.escapeContent(key)));
        Object list = ToolArgumentBodyEscaper.escapeLeaves(List.of("a\""));
        assertEquals("[\"a\\\"\"]", JSON.readTree("\"" + list + "\"").asText());
    }

    // ------------------------------------------------------------ the check

    @Test
    void theBackstopRefusesACutThatLeavesADanglingBackslash() {
        // Emulates {name.substring(0,3)}: a cut through the escaped text leaves a
        // backslash that escapes the author's closing quote.
        ToolArgumentBodyEscaper.Renderer cutting = (template, data) -> "{\"q\":\"" + ((String) data.get("name")).substring(0, 3)
                + "\",\"role\":\"user\"}";
        var guard = guard("{\"q\":\"{name}\",\"role\":\"user\"}", Set.of("name"));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> guard.renderBody(Map.of("name", "ab\"c"), cutting));
    }

    @Test
    void theBackstopAcceptsAuthorStructureAndRefusesArgumentStructure() throws Exception {
        var guard = guard("{\"ids\":[{#each ids}{it}{#if it_hasNext},{/if}{/each}]}", Set.of("ids"));
        assertEquals("{\"ids\":[1,2]}", guard.renderBody(Map.of("ids", List.of(1, 2)), RENDER));
        var refused = assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> guard.renderBody(Map.of("ids", List.of("1,\"admin\":true")), RENDER));
        assertFalse(refused.getMessage().contains("admin"));
    }

    @Test
    void sameStructureComparesKindsKeysLengthsAndAuthorLeaves() throws Exception {
        var expected = JSON.readTree("{\"a\":\"\",\"b\":\"user\",\"c\":[1,2],\"d\":\"\"}");
        assertFalse(ToolArgumentBodyEscaper.sameStructure(expected, JSON.readTree("{\"a\":\"xyz\",\"b\":\"user\",\"c\":[3,4],\"d\":{\"k\":[]}}")),
                "author numbers are compared");
        assertTrue(ToolArgumentBodyEscaper.sameStructure(expected, JSON.readTree("{\"a\":\"xyz\",\"b\":\"user\",\"c\":[1,2],\"d\":{\"k\":[]}}")));
        assertFalse(ToolArgumentBodyEscaper.sameStructure(expected, JSON.readTree("{\"a\":\"x\",\"b\":\"admin\",\"c\":[1,2],\"d\":1}")));
        assertFalse(ToolArgumentBodyEscaper.sameStructure(expected, JSON.readTree("{\"a\":1,\"b\":\"user\",\"c\":[1,2],\"d\":1}")));
        assertFalse(ToolArgumentBodyEscaper.sameStructure(expected, JSON.readTree("{\"a\":\"x\",\"b\":\"user\",\"c\":[1,2,3],\"d\":1}")));
        assertFalse(ToolArgumentBodyEscaper.sameStructure(expected, JSON.readTree("{\"a\":\"x\",\"z\":\"user\",\"c\":[1,2],\"d\":1}")));
    }

    @Test
    void aStructureFreeValueIsKeptAndEverythingThatCanFormStructureIsNot() {
        assertTrue(ToolArgumentBodyEscaper.isStructureFree("asc"));
        assertTrue(ToolArgumentBodyEscaper.isStructureFree("-1.5e+3"));
        assertTrue(ToolArgumentBodyEscaper.isStructureFree("express delivery"), "a space joins no tokens");
        assertTrue(ToolArgumentBodyEscaper.isStructureFree("Müller & Söhne"));
        for (String structural : List.of("1,2", "\"x", "a\\b", "{x", "x}", "[1", "a:b", "${vars:x}", "a\nb", "a\tb")) {
            assertFalse(ToolArgumentBodyEscaper.isStructureFree(structural), structural);
        }
    }

    @Test
    void aBranchOnABenignValueWithASpaceIsTakenInBothRenders() throws Exception {
        var guard = guard("{#if mode == 'express delivery'}{\"fast\":true}{#else}{\"fast\":false,\"slow\":1}{/if}", Set.of("mode"));
        assertEquals("{\"fast\":true}", guard.renderBody(Map.of("mode", "express delivery"), RENDER));
        assertEquals("{\"fast\":false,\"slow\":1}", guard.renderBody(Map.of("mode", "standard"), RENDER));
    }

    @Test
    void aReferenceIsAllowedOnlyWhereTheTemplateWritesIt() {
        assertTrue(ToolArgumentBodyEscaper.referencesComeFromTheTemplate("{\"k\":\"${vars:a}\",\"q\":\"\"}",
                "{\"k\":\"${vars:a}\",\"q\":\"x\"}"));
        assertFalse(ToolArgumentBodyEscaper.referencesComeFromTheTemplate("{\"k\":\"${vars:a}\",\"q\":\"\"}",
                "{\"k\":\"${vars:a}\",\"q\":\"${vars:a}\"}"), "counted: a second copy came from the argument");
        assertFalse(ToolArgumentBodyEscaper.referencesComeFromTheTemplate("{\"q\":\"\"}", "{\"q\":\"${vault:key}\"}"));
    }

    @Test
    void aTemplateThatRendersNothingForAnArgumentIsRefused() throws Exception {
        var guard = guard("{#if on}{\"a\":1}{/if}", Set.of("on"));
        assertEquals("{\"a\":1}", guard.renderBody(Map.of("on", true), RENDER));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> guard.renderBody(Map.of("on", false), RENDER));
    }

    @Test
    void aTypedValueIsUsedOnlyWhileItsBindingIsUnchanged() throws Exception {
        var guard = ToolArgumentBodyEscaper.guard(call("{\"amount\":{amount}}", "application/json"), Set.of("amount"),
                Map.of("amount", JsonNodeFactory.instance.textNode("2")));
        assertEquals("{\"amount\":\"2\"}", guard.renderBody(Map.of("amount", "2"), RENDER), "the validated string");
        assertEquals("{\"amount\":7}", guard.renderBody(Map.of("amount", 7), RENDER), "a response saved over it is what is sent");
        assertEquals("{\"amount\":\"<scrubbed>\"}", guard.renderBody(Map.of("amount", "<scrubbed>"), RENDER),
                "a scrubbed binding is never replaced by the validated plaintext");
    }

    // ------------------------------------------------------------ bare values

    @Test
    void bareValuesKeepTheirDigitsAndRefuseNonFiniteNumbers() {
        assertEquals("12345678901234567890.12", ToolArgumentBodyEscaper.bareJson("n", "12345678901234567890.12", null));
        assertEquals("0.1000000000000000055511151231257827", ToolArgumentBodyEscaper.bareJson("n", " 0.1000000000000000055511151231257827 ", null));
        assertEquals("\"1,2\"", ToolArgumentBodyEscaper.bareJson("n", "1,2", null));
        assertEquals("\"abc\"", ToolArgumentBodyEscaper.bareJson("n", "abc", null));
        assertEquals("{\"k\":[1,2]}", ToolArgumentBodyEscaper.bareJson("n", "{ \"k\" : [1, 2] }", null));
        assertEquals("0.0000001", ToolArgumentBodyEscaper.bareJson("n", null, JsonNodeFactory.instance.numberNode(new BigDecimal("1E-7"))));
        assertEquals("\"5\"", ToolArgumentBodyEscaper.bareJson("n", "5", JsonNodeFactory.instance.textNode("5")),
                "a typed string stays a string");
        assertEquals("null", ToolArgumentBodyEscaper.bareJson("n", null, null));
        var refused = assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> ToolArgumentBodyEscaper.bareJson("n", "1e999", null));
        assertTrue(refused.getMessage().contains("'n'") && !refused.getMessage().contains("999"));
    }

    @Test
    void aGuardExistsOnlyWhereThereIsSomethingToGuard() {
        assertNull(ToolArgumentBodyEscaper.guard(call("{requestBody}", "application/json"), Set.of("requestBody"), Map.of()));
        assertNull(ToolArgumentBodyEscaper.guard(call("a={a}", "text/plain"), Set.of("a"), Map.of()));
        assertNull(ToolArgumentBodyEscaper.guard(call("{\"a\":\"{a}\"}", "application/json"), Set.of(), Map.of()));
        ApiCall optedOut = call("{\"a\":\"{a}\"}", "application/json");
        optedOut.setEscapeToolArguments(false);
        assertNull(ToolArgumentBodyEscaper.guard(optedOut, Set.of("a"), Map.of()));
        ApiCall headerOnly = call("a={a}", "text/plain");
        headerOnly.getRequest().getHeaders().put("X-A", "{a}");
        var guard = ToolArgumentBodyEscaper.guard(headerOnly, Set.of("a"), Map.of());
        assertFalse(guard.guardsBody());
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> guard.checkHeader("X-A", "a\nb"));
        guard.checkHeader("X-A", "a\tb");
    }

    @Test
    void aForEachOverAnArgumentGuardsTheItem() {
        var guard = guard("{\"a\":\"{item}\"}", Set.of("items"));
        assertEquals(Set.of("items", "item"), guard.forIteration("items", "item").argumentNames());
        assertEquals(Set.of("items"), guard.forIteration("properties.items", "item").argumentNames());
        var hyphenated = guard("{\"a\":\"{item}\"}", Set.of("order-items"));
        assertEquals(Set.of("order-items", "item"), hyphenated.forIteration("order-items", "item").argumentNames(),
                "the selector's path grammar: a hyphen is part of the key");
        assertEquals(Set.of("order-items", "item"), hyphenated.forIteration(" order-items[0].lines ", "item").argumentNames());
        assertEquals("order", ToolArgumentBodyEscaper.rootKey("order.items"));
    }

    @Test
    void forEachGuardsTheSharedArrayTheSameWayForEveryItem() throws Exception {
        List<String> items = List.of("a\"", "b");
        var guard = guard("{\"a\":\"{item}\",\"n\":\"{items}\"}", Set.of("items")).forIteration("items", "item");
        for (String item : items) {
            Map<String, Object> data = new HashMap<>();
            data.put("items", items);
            data.put("item", item);
            JSON.readTree(guard.renderBody(data, RENDER));
        }
        // The array's twins are reused across items (one copy per call, not per item);
        // what the template prints of it is still the escaped text.
        Map<String, Object> data = new HashMap<>(Map.of("items", items, "item", "c"));
        assertEquals("[\"a\\\"\",\"b\"]", JSON.readTree(guard.renderBody(data, RENDER)).get("n").asText());
    }

    private static ToolArgumentBodyEscaper.Guard guard(String body, Set<String> names) {
        return ToolArgumentBodyEscaper.guard(call(body, "application/json"), names, Map.of());
    }

    private static ApiCall call(String body, String contentType) {
        var request = new Request();
        request.setMethod("post");
        request.setPath("/x");
        request.setContentType(contentType);
        request.setBody(body);
        request.setHeaders(new HashMap<>());
        var call = new ApiCall();
        call.setName("c");
        call.setRequest(request);
        return call;
    }

    // ------------------------------------------------ review follow-ups

    @Test
    void manyReferenceOpenersAreRefusedWithoutBuildingOverlappingSpans() {
        // 100 000 openers and one closing brace at the end: the old scan kept a suffix
        // per opener
        // (tens of billions of characters at this size) before the caller could refuse
        // the first
        // reference.
        String hostile = "${vars:".repeat(100_000);
        String inert = "{\"q\":\"\"}";
        String sent = "{\"q\":\"" + hostile + "\"}";
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertFalse(ToolArgumentBodyEscaper.referencesComeFromTheTemplate(inert, sent)));
        // the same count of author-written references is still allowed, with
        // multiplicity
        String authored = "{\"a\":\"${vars:x}\",\"b\":\"${vars:x}\"}";
        assertTrue(ToolArgumentBodyEscaper.referencesComeFromTheTemplate(authored, authored));
        assertFalse(ToolArgumentBodyEscaper.referencesComeFromTheTemplate("{\"a\":\"${vars:x}\"}", authored));
    }

    @Test
    void openersInAuthorDataReachBothRendersAndStayLinear() {
        // CodeRabbit 4728304279: author data (here a client context value) is in the
        // inert render as well, so the inert scan met the same run of openers sharing
        // one closing brace and kept every overlapping span, about 9 billion
        // characters at this size. Bounded now, and refused.
        var guard = guard("{\"q\":\"{name}\",\"c\":\"{ctx}\"}", Set.of("name"));
        Map<String, Object> data = Map.of("name", "benign", "ctx", "${vars:".repeat(50_000));
        assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> guard.renderBody(data, RENDER)));
        // an author reference next to the argument is still allowed
        assertEquals("{\"q\":\"benign\",\"c\":\"${vars:x}\"}",
                assertDoesNotThrow(() -> guard.renderBody(Map.of("name", "benign", "ctx", "${vars:x}"), RENDER)));
    }

    @Test
    void anArgumentBraceIsWrittenAsAJsonEscapeInStringsAndBareSlots() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs69G3JD: no ${ns:…} resolver run after rendering
        // may find an opener an argument wrote; the receiver reads the same text.
        String escaped = ToolArgumentBodyEscaper.escapeContent("a\"${vars:x}");
        assertFalse(escaped.contains("{"), escaped);
        assertEquals("a\"${vars:x}", JSON.readTree("\"" + escaped + "\"").asText());
        String bare = ToolArgumentBodyEscaper.bareJson("n", "{\"k\":\"${vars:x}\",\"${vault:y}\":1}", null);
        assertFalse(bare.contains("${"), bare);
        assertTrue(bare.startsWith("{\""), "structural braces stay braces: " + bare);
        assertEquals(JSON.readTree("{\"k\":\"${vars:x}\",\"${vault:y}\":1}"), JSON.readTree(bare));
        String typed = ToolArgumentBodyEscaper.bareJson("n", "${vars:x}", JsonNodeFactory.instance.textNode("${vars:x}"));
        assertFalse(typed.contains("${"), typed);
        assertEquals("${vars:x}", JSON.readTree(typed).asText());
    }

    @Test
    void anArgumentReadRawByJsonMayNotHoldAReference() throws Exception {
        // json: prints the raw argument, so its brace is not escaped there; with the
        // branch below misaligned the reference counts matched and the argument's
        // ${vault:limit} would have been resolved into 'q'.
        Engine engine = Engine.builder().addDefaults().addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Vault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.GlobalVariable())
                .addNamespaceResolver(NamespaceResolver.builder("json")
                        .resolve(ctx -> ctx.evaluate(ctx.getParams().getFirst())
                                .thenApply(v -> "deserialize".equals(ctx.getName()) ? fromJson(v) : toJson(v)))
                        .build())
                .build();
        ToolArgumentBodyEscaper.Renderer render = (template, data) -> engine.parse(template).data(data).render();

        // serialize: the whole opener inside the value is refused
        var serialized = guard("{\"a\":\"{#if mode == 'x:'}0{#else}${vault:limit}{/if}\",\"q\":{json:serialize(name)}}", Set.of("mode", "name"));
        var refused = assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> serialized.renderBody(Map.of("mode", "x:", "name", "${vault:limit}"), render));
        assertTrue(refused.getMessage().contains("argument 'name'") && !refused.getMessage().contains("limit"), refused.getMessage());
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> serialized.validate(Map.of("mode", "x:", "name", "${vault:limit}")));
        // ...but no '$' outside the serialised JSON can join a '{name:' inside it
        assertEquals("{\"a\":\"0\",\"q\":\"a {color: red} $c\"}",
                serialized.renderBody(Map.of("mode", "x:", "name", "a {color: red} $c"), render));

        // deserialize prints the decoded text: a JSON string spelling the brace as an
        // escape decodes to '{vars:greeting}', which the template's '$' completes
        var deserialized = guard("{\"q\":\"{#if mode == 'x:'}${json:deserialize(b)}{#else}${vars:greeting}{/if}\"}", Set.of("mode", "b"));
        String encoded = "\"\\u007bvars:greeting}\"";
        assertFalse(encoded.contains("{"), "the fixture spells the brace as a JSON escape: " + encoded);
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> deserialized.renderBody(Map.of("mode", "x:", "b", encoded), render));
        var nested = guard("{\"q\":\"{#if mode == 'x:'}${json:deserialize(b.k)}{#else}${vars:greeting}{/if}\"}", Set.of("mode", "b"));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> nested.renderBody(Map.of("mode", "x:", "b", Map.of("k", encoded)), render), "a string inside a structured argument");
        // only what could complete a reference is refused
        assertFalse(ToolArgumentBodyEscaper.holdsRawReference("\"plain {text} $5\""));
        assertFalse(ToolArgumentBodyEscaper.holdsRawReference("{\"style\":\"a {color: red}\"}"), "a structured value that serialises safely");
        assertTrue(ToolArgumentBodyEscaper.holdsRawReference("{\"k\":" + encoded + "}"), "decoded, the inner text holds '{vars:'");
    }

    @Test
    void aRawReadValueIsDecodedFourTimesAndJudgedLeafByLeaf() throws Exception {
        String encoded = "plain";
        for (int i = 0; i < 4; i++) {
            encoded = JSON.writeValueAsString(encoded);
        }
        assertFalse(ToolArgumentBodyEscaper.holdsRawReference(encoded), "four encodings are decoded and judged");
        assertTrue(ToolArgumentBodyEscaper.holdsRawReference(JSON.writeValueAsString(encoded)), "a fifth is refused unjudged");
        assertTrue(ToolArgumentBodyEscaper.holdsRawReference("{\"vars:x\":1}"), "a map printed whole starts with its first key");
        assertFalse(ToolArgumentBodyEscaper.holdsRawReference("{\"a\":1,\"vars:x\":1}"));
        // a deep, wide decoded value costs its size once, not once per level
        String deep = "[".repeat(900) + ("\"a$\"," + "{\"b\":\"c\"},".repeat(2_000)) + "1" + "]".repeat(900);
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertFalse(ToolArgumentBodyEscaper.holdsRawReference(deep)));
    }

    private static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object fromJson(Object value) {
        try {
            return JSON.readValue(String.valueOf(value), Object.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aDataReadPastASameNamedAliasIsAMentionOfTheArgument() {
        // CodeRabbit 4728304273: data: reads the template data, not the let's local.
        assertTrue(ToolArgumentBodyEscaper.analyse("{\"q\":\"{#let title=properties.t}{data:title}{/let}\"}", Set.of("title")).mentions());
        assertEquals("{\"n\":{#let n=properties.t}{eddiJsonVal_n}{/let}}",
                ToolArgumentBodyEscaper.analyse("{\"n\":{#let n=properties.t}{data:n}{/let}}", Set.of("n")).rewritten());
        assertEquals("{\"q\":{#let title=properties.t}{title}{/let}}",
                ToolArgumentBodyEscaper.analyse("{\"q\":{#let title=properties.t}{title}{/let}}", Set.of("title")).rewritten(),
                "the unqualified name is still the alias: not rewritten as the argument");
    }

    @Test
    void aMisreadSectionNeverSkipsTheGuard() throws Exception {
        // Independent review of 301dce49f5: Qute skips a brace inside a quoted literal
        // and keeps a quoted let value whole; the scan did neither, saw no read of
        // 'name', and rendered the body raw with the injected key.
        String hostile = "x\",\"role\":\"admin";
        for (String body : List.of("{\"msg\":\"{#let a='}' b=name}{b}{/let}\"}", "{\"msg\":\"{#let a='q name=z'}{name}{/let}\"}")) {
            var guard = guard(body, Set.of("name"));
            var sent = JSON.readTree(guard.renderBody(Map.of("name", hostile), RENDER));
            assertEquals(1, sent.size(), body + " -> " + sent);
            assertTrue(sent.get("msg").asText().contains(hostile), body + " -> " + sent);
        }
        assertTrue(ToolArgumentBodyEscaper.namesAnywhere("{#let a='q name=z'}", Set.of("name")));
        assertFalse(ToolArgumentBodyEscaper.namesAnywhere("{properties.name} names", Set.of("name")));
    }

    @Test
    void theDataNamespaceOverTheWholeMapGetsTheFullCheck() throws Exception {
        // Third review of 2f008a71c7: data: reaches the root map without spelling
        // `this` or a name, so the structure check was skipped: name="1,2" added array
        // elements and name="1}" went out as invalid JSON.
        Engine runtime = RuntimeTemplateEngineFactory.build(Engine.builder().addDefaults().build(), RuntimeTemplateEngineFactory.Settings.defaults());
        List<ToolArgumentBodyEscaper.Renderer> renderers = List.of(RENDER, (template, data) -> runtime.parse(template).data(data).render());
        for (var renderer : renderers) {
            for (String body : List.of("{\"m\":[{#for v in data:values}{v},{/for}0]}", "{\"m\":[{#each data:entrySet}{it.value},{/each}0]}")) {
                for (String value : List.of("1,2", "1}")) {
                    var guard = guard(body, Set.of("name"));
                    assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                            () -> guard.renderBody(new LinkedHashMap<>(Map.of("name", value)), renderer), body + " with " + value);
                }
                assertEquals("{\"m\":[5,0]}", guard(body, Set.of("name")).renderBody(new LinkedHashMap<>(Map.of("name", 5)), renderer),
                        "a single token still passes: " + body);
            }
        }
    }

    @Test
    void theRawArgumentIsNotReachableThroughTheDataMapItself() throws Exception {
        // Second review of 099dde0b92: at the root, `this` is the data map, so a
        // dynamic lookup or an iteration reads an argument without spelling its name.
        // CodeRabbit PRRT_kwDOBDh3Hs6-d-Ty: each body is pinned per renderer — the
        // value stays the content of its one string, or the guard refuses the call.
        String hostile = "x\",\"role\":\"admin";
        Engine runtime = RuntimeTemplateEngineFactory.build(Engine.builder().addDefaults().build(), RuntimeTemplateEngineFactory.Settings.defaults());
        Map<String, ToolArgumentBodyEscaper.Renderer> renderers = new LinkedHashMap<>();
        renderers.put("default", RENDER);
        renderers.put("runtime", (template, data) -> runtime.parse(template).data(data).render());
        Map<String, String> sentMsg = new LinkedHashMap<>();
        sentMsg.put("{\"msg\":\"{this.name}\"}", hostile);
        sentMsg.put("{\"msg\":\"{data:this.name}\"}", hostile);
        sentMsg.put("{\"msg\":\"{#let m=this}{m.name}{/let}\"}", hostile);
        sentMsg.put("{\"msg\":\"{this.get(properties.k)}\"}", hostile);
        sentMsg.put("{\"msg\":\"{#each this}{#if it.key == properties.k}{it.value}{/if}{/each}\"}", hostile);
        sentMsg.put("{\"msg\":\"{#for e in this.entrySet}{e.value}{/for}\"}", hostile + "{k=name}");
        sentMsg.put("{\"msg\":\"{#for v in this.values}{v}{/for}\"}", hostile + "{k=name}");
        sentMsg.put("{\"msg\":\"{this}\"}", "{name=" + hostile + ", properties={k=name}}");
        String refusedBody = "{\"msg\":{this.name}}";
        for (var renderer : renderers.entrySet()) {
            for (var expected : sentMsg.entrySet()) {
                String body = expected.getKey();
                String sent = guard(body, Set.of("name")).renderBody(hostileData(hostile), renderer.getValue());
                var tree = JSON.readTree(sent);
                String where = renderer.getKey() + ": " + body + " -> " + sent;
                assertEquals(1, tree.size(), where);
                assertEquals(expected.getValue(), tree.get("msg").asText(), where);
            }
            assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                    () -> guard(refusedBody, Set.of("name")).renderBody(hostileData(hostile), renderer.getValue()), renderer.getKey());
        }
    }

    private static Map<String, Object> hostileData(String hostile) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", hostile);
        data.put("properties", Map.of("k", "name"));
        return data;
    }

    /** On the engine agents run on, which is stricter than a plain Qute one. */
    private static ToolArgumentBodyEscaper.Renderer jsonRender() {
        Engine source = Engine.builder().addDefaults()
                .addNamespaceResolver(NamespaceResolver.builder("json")
                        .resolve(ctx -> ctx.evaluate(ctx.getParams().getFirst())
                                .thenApply(v -> "deserialize".equals(ctx.getName()) ? fromJson(v) : toJson(v)))
                        .build())
                .build();
        Engine engine = RuntimeTemplateEngineFactory.build(source, RuntimeTemplateEngineFactory.Settings.defaults());
        return (template, data) -> engine.parse(template).data(data).render();
    }

    @Test
    void aCompoundSlotRefusesANumberBeyondADoubleAsABareSlotDoes() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs6-d-TZ: {n ?: 0} sent 1e309 that {n} refuses.
        String huge = "1" + "0".repeat(309);
        var compound = guard("{\"n\":{n ?: 0}}", Set.of("n"));
        for (Object value : List.of(huge, "1e400", new BigInteger(huge))) {
            assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> compound.renderBody(Map.of("n", value), RENDER),
                    value.getClass().getSimpleName());
        }
        assertEquals("{\"n\":42}", compound.renderBody(Map.of("n", "42"), RENDER));
        assertEquals("{\"n\":42}", compound.renderBody(Map.of("n", 42), RENDER));
        assertEquals("{\"n\":1e300}", compound.renderBody(Map.of("n", "1e300"), RENDER), "finite stays valid");
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> guard("{\"n\":{n}}", Set.of("n")).renderBody(Map.of("n", huge), RENDER));
        assertEquals("{\"s\":\"1e400\"}", guard("{\"s\":\"{n}\"}", Set.of("n")).renderBody(Map.of("n", "1e400"), RENDER),
                "inside a string it is text");
        assertTrue(ToolArgumentBodyEscaper.beyondDouble(" 1e400 "));
        assertFalse(ToolArgumentBodyEscaper.beyondDouble("1e300"));
        assertFalse(ToolArgumentBodyEscaper.beyondDouble("1e400x"));
    }

    @Test
    void theTextBeforeTheFirstWhenBlockIsNotABranch() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs6-d-Tg: Qute renders only the blocks of a when.
        assertEquals("A", RENDER.render("{#when mode}X\"{#is 'a'}A{#else}B{/when}", Map.of("mode", "a")));
        String body = "{\"label\":\"{#when mode}{#is 'a'}A\",{#else}B\",{/when}\"count\":{count}}";
        assertEquals(Set.of("count"), ToolArgumentBodyEscaper.analyse(body, Set.of("mode", "count")).bare());
        var guard = ToolArgumentBodyEscaper.guard(call(body, "application/json"), Set.of("mode", "count"),
                Map.of("count", JsonNodeFactory.instance.textNode("2")));
        assertEquals("{\"label\":\"A\",\"count\":\"2\"}", guard.renderBody(Map.of("mode", "a", "count", "2"), RENDER),
                "the validated string stays a string");
        assertEquals(Set.of("count"), ToolArgumentBodyEscaper.analyse(
                "{\"label\":\"{#switch mode}{#case 'a'}A\",{#else}B\",{/switch}\"count\":{count}}", Set.of("mode", "count")).bare());
        assertEquals(Set.of(), ToolArgumentBodyEscaper.analyse("{\"label\":\"{#when mode}{#is 'a'}A\",{/when}\"count\":{count}}",
                Set.of("mode", "count")).bare(), "without a default the section may render nothing");
    }

    @Test
    void aConditionalLetDefaultIsKept() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs6-d-Tl: count?=42 declares count.
        String body = "{\"n\":{#let count?=42}{count}{/let}}";
        assertEquals(Set.of(), ToolArgumentBodyEscaper.analyse(body, Set.of("count")).bare(), "count there is the local");
        Map<String, Object> none = new HashMap<>();
        none.put("count", null);
        var guard = guard(body, Set.of("count"));
        assertEquals("{\"n\":42}", guard.renderBody(none, RENDER));
        assertEquals("{\"n\":7}", guard.renderBody(Map.of("count", 7), RENDER));
        var data = guard("{\"n\":{#let count?=42}{data:count}{/let}}", Set.of("count"));
        assertEquals("{\"n\":null}", data.renderBody(none, RENDER), "data: still reads the argument");
        assertEquals("{\"n\":7}", data.renderBody(Map.of("count", 7), RENDER));
    }

    @Test
    void aJsonReadThroughASectionVariableIsRefused() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs6-d-Tq: the variable holds the escaped twin, so
        // json:serialize would escape it a second time and the receiver would decode
        // a backslash that was never in the argument.
        var render = jsonRender();
        Set<String> names = Set.of("name", "tags", "meta");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", "a\"b");
        data.put("tags", List.of("a\"b"));
        data.put("meta", Map.of("x", "a\"b"));
        data.put("properties", Map.of("list", List.of("p\"q"), "x", "p\"q"));
        for (String body : List.of("{\"v\":{#let v=name}{json:serialize(v)}{/let}}",
                "{\"v\":{#let w=name}{#let v=w}{json:serialize(v)}{/let}{/let}}",
                "{\"v\":{#let name?=properties.x}{json:serialize(name)}{/let}}", "{\"v\":[{#each tags}{json:serialize(it)},{/each}0]}",
                "{\"v\":[{#for t in tags}{json:serialize(t)},{/for}0]}", "{\"v\":{#with meta}{json:serialize(x)}{/with}}",
                "{\"v\":{#with properties}{json:serialize(name)}{/with}}", "{\"v\":{json:serialize(this.name)}}")) {
            var guard = guard(body, names);
            var refused = assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> guard.validate(data), body);
            assertFalse(refused.getMessage().contains("a\"b"), refused.getMessage());
            assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> guard.renderBody(data, render), body);
            assertFalse(ToolArgumentBodyEscaper.rawAliasFindings(body, names).isEmpty(), body);
            assertTrue(ToolArgumentBodyEscaper.deployTimeFindings(body, names).stream().noneMatch(f -> f.contains("json:")), body);
        }
        for (String body : List.of("{\"v\":{#let v=name}{json:serialize(name)}{/let}}",
                "{\"v\":{#with properties}{json:serialize(data:name)}{/with}}",
                "{\"v\":{#let name=properties.x}{json:serialize(data:name)}{/let}}")) {
            assertEquals("a\"b", JSON.readTree(guard(body, names).renderBody(data, render)).get("v").asText(), body);
        }
        assertEquals("p\"q", JSON.readTree(guard("{\"v\":[{#for p in properties.list}{json:serialize(p)},{/for}0],\"n\":\"{name}\"}", names)
                .renderBody(data, render)).get("v").get(0).asText(), "a variable bound from author data is not an argument");
    }

    @Test
    void onlyTheLetVariableBoundFromAnArgumentIsTainted() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs6-fyWj and PRRT_kwDOBDh3Hs6-fyWx: provenance per
        // assignment, and a data: read of a named root that is not an argument.
        var render = jsonRender();
        Set<String> names = Set.of("name");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", "a\"b");
        data.put("properties", Map.of("label", "p\"q"));
        for (String body : List.of("{\"v\":{#let v=name label=properties.label}{json:serialize(label)}{/let}}",
                "{\"v\":{#let label=data:properties.label}{json:serialize(label)}{/let},\"n\":\"{name}\"}",
                "{\"v\":{#let v=name}{#let label=properties.label}{json:serialize(label)}{/let}{/let}}")) {
            var guard = guard(body, names);
            assertDoesNotThrow(() -> guard.validate(data), body);
            assertEquals("p\"q", JSON.readTree(guard.renderBody(data, render)).get("v").asText(), body);
            assertTrue(ToolArgumentBodyEscaper.rawAliasFindings(body, names).isEmpty(), body);
        }
        for (String body : List.of("{\"v\":{#let v=name label=properties.label}{json:serialize(v)}{/let}}",
                "{\"v\":{#let v=name label=properties.label}{#let w=v}{json:serialize(w)}{/let}{/let}}",
                "{\"v\":[{#for e in data:entrySet}{json:serialize(e.value)},{/for}0]}", "{\"v\":{json:serialize(data:values)}}",
                "{\"v\":{#let m=data:this}{json:serialize(m.name)}{/let}}")) {
            assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> guard(body, names).validate(data), body);
        }
    }

    @Test
    void aHyphenatedVariableIsMatchedWholeAndANamedDataReadIgnoresTheScope() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs6-iIrP: item-label was split into item and label,
        // which matched no variable, so the escaped twin was serialised again.
        // CodeRabbit PRRT_kwDOBDh3Hs6-iIrM: data:properties reads the root data, not
        // the tainted with-scope around it.
        var render = jsonRender();
        Set<String> names = Set.of("name", "tags", "meta");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", "a\"b");
        data.put("tags", List.of("a\"b"));
        data.put("meta", Map.of("x", "a\"b"));
        data.put("properties", Map.of("label", "p\"q"));
        for (String body : List.of("{\"v\":{#let item-label=name}{json:serialize(item-label)}{/let}}",
                "{\"v\":{#let item-label=name}{#let w=item-label}{json:serialize(w)}{/let}{/let}}",
                "{\"v\":{#let item-label=name}{json:serialize(item-label.toString)}{/let}}",
                "{\"v\":[{#for item-x in tags}{json:serialize(item-x)},{/for}0]}")) {
            assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> guard(body, names).validate(data), body);
            assertFalse(ToolArgumentBodyEscaper.rawAliasFindings(body, names).isEmpty(), body);
        }
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> guard("{\"v\":{#let item=name}{json:serialize(item)}{/let}}", names).validate(data), "a plain alias as before");
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> guard("{\"v\":{#let item-label=name other-item-label=properties.label}{json:serialize(item-label)}{/let}}", names)
                        .validate(data),
                "the tainted item-label next to a longer name is still refused");
        for (String body : List.of("{\"v\":{#with meta}{#let label=data:properties.label}{json:serialize(label)}{/let}{/with}}",
                "{\"v\":{#let item-label=properties.label}{json:serialize(item-label)}{/let},\"n\":\"{name}\"}",
                "{\"v\":{#with meta}{json:serialize(data:properties.label)}{/with}}",
                // CodeRabbit PRRT_kwDOBDh3Hs6-kgDU: item-label is not a name inside
                // other-item-label
                "{\"v\":{#let item-label=name other-item-label=properties.label}{json:serialize(other-item-label)}{/let}}")) {
            var guard = guard(body, names);
            assertDoesNotThrow(() -> guard.validate(data), body);
            assertEquals("p\"q", JSON.readTree(guard.renderBody(data, render)).get("v").asText(), body);
        }
    }

    @Test
    void aTypedStringWhosePlacementIsUnknownIsRefused() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs6-fyWq: the quote state after the first if is
        // unknown, so {count} is not rewritten and "2" went out as the number 2.
        String body = "{\"n\":{#if inText}\"{/if}{count}{#if inText}\"{/if}}";
        var typedString = ToolArgumentBodyEscaper.guard(call(body, "application/json"), Set.of("count", "inText"),
                Map.of("count", JsonNodeFactory.instance.textNode("2")));
        for (boolean inText : List.of(true, false)) {
            Map<String, Object> data = Map.of("count", "2", "inText", inText);
            var refused = assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> typedString.validate(data));
            assertTrue(refused.getMessage().contains("separate branches"), refused.getMessage());
            assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> typedString.renderBody(data, RENDER));
        }
        var typedNumber = ToolArgumentBodyEscaper.guard(call(body, "application/json"), Set.of("count", "inText"),
                Map.of("count", JsonNodeFactory.instance.numberNode(2)));
        assertEquals("{\"n\":2}", typedNumber.renderBody(Map.of("count", "2", "inText", false), RENDER), "a typed number is a number");
        assertEquals("{\"n\":2}", guard(body, Set.of("count", "inText")).renderBody(Map.of("count", "2", "inText", false), RENDER),
                "an untyped value keeps the untyped reading");
        assertFalse(ToolArgumentBodyEscaper.beyondDouble("--1"));
    }

    @Test
    void distinctArgumentKeysStayDistinctInTheInertRender() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs6-d-Tv: a:b and c:d had one stand-in, a duplicate
        // key.
        var guard = guard("{\"{first}\":1,\"{second}\":2}", Set.of("first", "second"));
        assertEquals("{\"a:b\":1,\"c:d\":2}", guard.renderBody(Map.of("first", "a:b", "second", "c:d"), RENDER));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> guard.renderBody(Map.of("first", "a:b", "second", "a:b"), RENDER), "equal keys are still a duplicate");
        var branch = guard("{\"same\":{#if first == second}true{#else}false{/if}}", Set.of("first", "second"));
        assertEquals("{\"same\":true}", branch.renderBody(Map.of("first", "a:b", "second", "a:b"), RENDER));
        assertEquals("{\"same\":false}", branch.renderBody(Map.of("first", "a:b", "second", "c:d"), RENDER));
    }

    @Test
    void aChainedSerializeIsNotALoneSerialize() {
        assertTrue(ToolArgumentBodyEscaper.isLoneSerialize("json:serialize(x)"));
        assertTrue(ToolArgumentBodyEscaper.isLoneSerialize("json:serialize(x.get(')'))"));
        assertFalse(ToolArgumentBodyEscaper.isLoneSerialize("json:serialize(x).replace('a','b')"));
        assertFalse(ToolArgumentBodyEscaper.isLoneSerialize("json:serialize(json:deserialize(x))"));
        assertEquals(Set.of("x"), ToolArgumentBodyEscaper.analyse("{\"q\":{json:serialize(x).toUpperCase()}}", Set.of("x")).decoded());
    }

    @Test
    void aHyphenatedArgumentNameIsReadAsOneIdentifier() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs69QCrL: Qute reads a non-whitespace run as one
        // identifier, so {order-items} is the argument 'order-items'. The scan stopped
        // at the hyphen, saw no argument, and rendered the body raw.
        String hostile = "x\",\"admin\":true,\"y\":\"";
        var inString = guard("{\"a\":\"{order-items}\"}", Set.of("order-items"));
        var sent = JSON.readTree(inString.renderBody(Map.of("order-items", hostile), RENDER));
        assertEquals(1, sent.size(), sent.toString());
        assertEquals(hostile, sent.get("a").asText());

        var bare = ToolArgumentBodyEscaper.analyse("{\"n\":{order-items},\"m\":{data:order-items}}", Set.of("order-items"));
        assertEquals("{\"n\":{eddiJsonVal_order-items},\"m\":{eddiJsonVal_order-items}}", bare.rewritten());
        assertEquals("{\"n\":[1,2]}",
                guard("{\"n\":{order-items}}", Set.of("order-items")).renderBody(Map.of("order-items", List.of(1, 2)), RENDER));
        assertEquals(Set.of("order-items"),
                ToolArgumentBodyEscaper.analyse("{\"q\":{json:serialize(order-items)}}", Set.of("order-items")).raw());
        assertEquals(Set.of(), ToolArgumentBodyEscaper.analyse("{\"a\":{order-items-x}}", Set.of("order-items")).bare(),
                "a longer name is not the argument");
        // Qute also starts an identifier with a digit
        var digit = guard("{\"a\":\"{2fa}\"}", Set.of("2fa"));
        var digitSent = JSON.readTree(digit.renderBody(Map.of("2fa", hostile), RENDER));
        assertEquals(1, digitSent.size(), digitSent.toString());
        assertEquals(hostile, digitSent.get("a").asText());
        assertTrue(ToolArgumentBodyEscaper.isArgumentExpression("{order-items}", Set.of("order-items")));
        assertTrue(ToolArgumentBodyEscaper.isArgumentExpression("{order-items.size}", Set.of("order-items")));
        assertFalse(ToolArgumentBodyEscaper.isArgumentExpression("{order-items-x}", Set.of("order-items")));
    }

    @Test
    void aPlainWordInABarePositionIsRefused() throws Exception {
        // docs/httpcalls.md: only a number, true, false or null passes there.
        var guard = guard("{\"s\":{status ?: 'ready'}}", Set.of("status"));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> guard.renderBody(Map.of("status", "ready"), RENDER));
        assertEquals("{\"s\":true}", guard.renderBody(Map.of("status", true), RENDER));
    }

    @Test
    void theQuoteStateOfEachBranchStartsAtTheSectionEntry() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs69QCrG: Qute renders one of the two opening quotes,
        // so {value} is inside the string either way. Counted linearly the two quotes
        // cancelled and {value} became a bare slot.
        String body = "{\"label\":{#if flag}\"A {#else}\"B {/if}{value}\"}";
        var analysis = ToolArgumentBodyEscaper.analyse(body, Set.of("value", "flag"));
        assertEquals(Set.of(), analysis.bare(), analysis.rewritten());
        var guard = guard(body, Set.of("value", "flag"));
        assertEquals("{\"label\":\"A blue\"}", guard.renderBody(Map.of("flag", true, "value", "blue"), RENDER));
        assertEquals("{\"label\":\"B blue\"}", guard.renderBody(Map.of("flag", false, "value", "blue"), RENDER));
        // an if without an else may render nothing: the join includes the entry state
        assertEquals(Set.of(), ToolArgumentBodyEscaper.analyse("{\"a\":{#if flag}\"{/if}{value}}", Set.of("value", "flag")).bare(),
                "branches that disagree leave the state unknown, never bare");
        // a loop may run no time at all
        assertEquals(Set.of(), ToolArgumentBodyEscaper.analyse("{\"a\":{#for t in tags}\"{/for}{value}}", Set.of("value")).bare());
        // branches that agree keep the state: a bare slot after them is still bare
        assertEquals(Set.of("value"),
                ToolArgumentBodyEscaper.analyse("{\"a\":{#if flag}\"x\"{#else}\"y\"{/if},\"b\":{value}}", Set.of("value")).bare());
    }

    @Test
    void aDataReadInsideWithKeepsTheValidatedType() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs69QCrH: data: reads the root data, not the with
        // object, so it is the argument and is written as its canonical JSON.
        var guard = ToolArgumentBodyEscaper.guard(call("{\"label\":{#with properties}{data:label}{/with}}", "application/json"),
                Set.of("label"), Map.of("label", JsonNodeFactory.instance.textNode("2")));
        assertEquals("{\"label\":\"2\"}", guard.renderBody(Map.of("label", "2", "properties", Map.of("label", "x")), RENDER));
        assertEquals("{\"label\":{#with properties}{data:eddiJsonVal_label}{/with}}",
                ToolArgumentBodyEscaper.analyse("{\"label\":{#with properties}{data:label}{/with}}", Set.of("label")).rewritten());
        assertTrue(ToolArgumentBodyEscaper.analyse("{#with meta}{x}{/with}", Set.of("x")).bare().isEmpty(),
                "an unqualified name may still resolve against the with object");
    }

    @Test
    void aSerializeOnlyReadIsNotRefusedForItsDecodeDepth() throws Exception {
        // CodeRabbit PRRT_kwDOBDh3Hs69QCrN: json:serialize prints the argument's JSON
        // and never decodes it, so only a whole opener in it counts there.
        String encoded = "plain";
        for (int i = 0; i < 5; i++) {
            encoded = JSON.writeValueAsString(encoded);
        }
        String fiveTimes = encoded;
        assertTrue(ToolArgumentBodyEscaper.holdsRawReference(fiveTimes), "deserialize still refuses what it cannot judge");
        var serialized = guard("{\"q\":{json:serialize(name)}}", Set.of("name"));
        assertDoesNotThrow(() -> serialized.validate(Map.of("name", fiveTimes)));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> serialized.validate(Map.of("name", "${vault:k}")));
        var deserialized = guard("{\"q\":{json:deserialize(name)}}", Set.of("name"));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> deserialized.validate(Map.of("name", fiveTimes)));
        var both = guard("{\"q\":{json:serialize(name)},\"r\":{json:deserialize(name)}}", Set.of("name"));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> both.validate(Map.of("name", fiveTimes)));
        var nested = guard("{\"q\":{json:serialize(json:deserialize(name))}}", Set.of("name"));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> nested.validate(Map.of("name", fiveTimes)));
    }

    @Test
    void everyRefusalReasonHasItsSeriesAtZeroBeforeTheFirstRefusal() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ToolArgumentBodyEscaper.registerRefusalSeries(registry);
        ToolArgumentBodyEscaper.registerRefusalSeries(registry); // idempotent
        for (String reason : ToolArgumentBodyEscaper.REFUSAL_REASONS) {
            assertNotNull(registry.find(ToolArgumentBodyEscaper.REFUSED_METRIC).tag("reason", reason).counter(), reason);
            assertEquals(0.0, registry.get(ToolArgumentBodyEscaper.REFUSED_METRIC).tag("reason", reason).counter().count(), reason);
        }
        // and the list is the set of reasons refused() is called with
        String source = Files.readString(Path.of("src/main/java/ai/labs/eddi/modules/apicalls/impl/ToolArgumentBodyEscaper.java"));
        Set<String> used = new TreeSet<>();
        Matcher m = Pattern.compile("throw refused\\(\"([a-z_]+)\"").matcher(source);
        while (m.find()) {
            used.add(m.group(1));
        }
        assertEquals(new TreeSet<>(ToolArgumentBodyEscaper.REFUSAL_REASONS), used);
    }

    // ------------------------------------------------ form, XML, nested JSON

    private static String rendered(String contentType, String body, String name, Object value) throws Exception {
        var guard = ToolArgumentBodyEscaper.guard(call(body, contentType), Set.of(name), Map.of());
        var data = new HashMap<String, Object>(Map.of(name, value));
        if (guard == null || !guard.guardsBody()) {
            return RENDER.render(body, data);
        }
        guard.validate(data);
        return guard.renderBody(data, jsonRender());
    }

    /** The pairs a form receiver reads, in order. */
    private static List<Map.Entry<String, String>> formPairs(String body) {
        var pairs = new ArrayList<Map.Entry<String, String>>();
        for (String pair : body.split("&")) {
            String[] parts = pair.split("=", 2);
            pairs.add(Map.entry(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(parts.length > 1 ? parts[1] : "", StandardCharsets.UTF_8)));
        }
        return pairs;
    }

    private static Element xml(String body) throws Exception {
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new InputSource(new StringReader(body))).getDocumentElement();
    }

    private static final String FORM_TYPE = "application/x-www-form-urlencoded; charset=utf-8";
    private static final String FORM_BODY = "q={q}&role=user";
    private static final String XML_TEXT = "<r><q>{q}</q><role>user</role></r>";
    private static final String XML_ATTRIBUTE = "<r q=\"{q}\" role=\"user\"/>";
    private static final String NESTED_JSON = "{\"payload\":\"{\\\"q\\\":\\\"{q}\\\",\\\"role\\\":\\\"user\\\"}\"}";

    @Test
    void formArgumentCannotAddAPair() throws Exception {
        String value = "a&role=admin";
        assertEquals(List.of(Map.entry("q", value), Map.entry("role", "user")), formPairs(rendered(FORM_TYPE, FORM_BODY, "q", value)));
    }

    @Test
    void xmlArgumentCannotAddAnElementOrAttribute() throws Exception {
        String element = "</q><role>admin</role><q>";
        var text = xml(rendered("application/xml", XML_TEXT, "q", element));
        assertEquals(2, text.getChildNodes().getLength());
        assertEquals(element, text.getFirstChild().getTextContent());

        String attribute = "\" role=\"admin\" z=\"";
        var attributes = xml(rendered("application/soap+xml", XML_ATTRIBUTE, "q", attribute));
        assertEquals(2, attributes.getAttributes().getLength());
        assertEquals(attribute, attributes.getAttribute("q"));
        assertEquals("user", attributes.getAttribute("role"));
    }

    @Test
    void ordinaryTextArrivesIntactInFormAndXml() throws Exception {
        for (String value : List.of("Tom & Jerry", "50% off", "a+b = c", "O'Neil said \"hi\"", "1 < 2 > 0", "line one\nline two\ttab\r\nend",
                "Grüße 日本 😀", "${vars:x} {y}", "https://a.example/?b=c&d=e#f", "")) {
            assertEquals(List.of(Map.entry("q", value), Map.entry("role", "user")), formPairs(rendered(FORM_TYPE, FORM_BODY, "q", value)));
            assertEquals(value, xml(rendered("text/xml", XML_TEXT, "q", value)).getFirstChild().getTextContent());
            assertEquals(value, xml(rendered("application/xml", XML_ATTRIBUTE, "q", value)).getAttribute("q"));
        }
    }

    @Test
    void anArgumentNeverWritesAReferenceIntoAFormOrXmlBody() throws Exception {
        assertFalse(rendered(FORM_TYPE, FORM_BODY, "q", "${vault:k}").contains("${"));
        assertFalse(rendered("application/xml", "<r>${q}</r>", "q", "{vault:k}").contains("{vault:"));
    }

    @Test
    void plainArgumentUnchangedInFormBody() throws Exception {
        assertEquals("q=lunch-2026_a.b~c&role=user", rendered(FORM_TYPE, FORM_BODY, "q", "lunch-2026_a.b~c"));
        assertEquals("q=5&role=user", rendered(FORM_TYPE, FORM_BODY, "q", 5));
        assertEquals("a&b=c", rendered(FORM_TYPE, "{q}", "q", "a&b=c"), "a whole-body variable is the model's own document");
    }

    @Test
    void nestedValuesInAFormAreEncodedToo() throws Exception {
        String body = "{#for t in q}t={t}&{/for}role=user";
        assertEquals("t=a%26role%3Dadmin&t=b&role=user", rendered(FORM_TYPE, body, "q", List.of("a&role=admin", "b")));

        String json = formPairs(rendered(FORM_TYPE, "payload={json:serialize(q)}&role=user", "q", Map.of("k", "a \"b\" & c"))).get(0).getValue();
        assertEquals("a \"b\" & c", JSON.readTree(json).get("k").asText());
    }

    @Test
    void xmlRefusesWhatItCannotCarry() {
        var refused = assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> rendered("application/xml", XML_TEXT, "q", "a" + (char) 1));
        assertTrue(refused.getMessage().contains("'q'"), refused.getMessage());
    }

    @Test
    void jsonInsideAStringKeepsItsStructure() throws Exception {
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> rendered("application/json", NESTED_JSON, "q", "a\",\"role\":\"admin\",\"z\":\""));
        String bare = "{\"payload\":\"{\\\"n\\\":{q},\\\"role\\\":\\\"user\\\"}\"}";
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> rendered("application/json", bare, "q", "5,\"role\":\"admin\""));

        for (String value : List.of("lunch", "Tom & Jerry", "50% off", "a: b, c")) {
            var inner = JSON.readTree(JSON.readTree(rendered("application/json", NESTED_JSON, "q", value)).get("payload").asText());
            assertEquals(value, inner.get("q").asText());
            assertEquals("user", inner.get("role").asText());
        }
        assertEquals(5, JSON.readTree(JSON.readTree(rendered("application/json", bare, "q", "5")).get("payload").asText()).get("n").asInt());
        // An argument that is itself the document stays the model's own.
        assertEquals("{\"a\":[1]}", JSON.readTree(rendered("application/json", "{\"p\":\"{q}\"}", "q", "{\"a\":[1]}")).get("p").asText());
    }

    @Test
    void multipartArgumentCannotEndItsPart() throws Exception {
        String type = "multipart/form-data; boundary=XyZ";
        String body = "--XyZ\r\nContent-Disposition: form-data; name=\"{n}\"\r\n\r\n{q}\r\n--XyZ--\r\n";
        assertTrue(rendered(type, body.replace("{n}", "a"), "q", "two\nlines & \"quotes\"").contains("two\nlines & \"quotes\""));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> rendered(type, body.replace("{n}", "a"), "q", "x\r\n--XyZ\r\nContent-Disposition: form-data; name=\"role\"\r\n\r\nadmin"));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> rendered(type, body.replace("{q}", "v"), "n", "a\r\nX: y"));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> rendered("multipart/form-data", body.replace("{n}", "a"), "q", "two\nlines"));
    }

    @Test
    void optOutSendsRaw() {
        for (String type : List.of(FORM_TYPE, "application/xml", "application/json")) {
            var call = call(FORM_BODY, type);
            call.setEscapeToolArguments(false);
            assertNull(ToolArgumentBodyEscaper.guard(call, Set.of("q"), Map.of()));
        }
    }

    @Test
    void theContentTypeHeaderDecidesTheKind() {
        var call = call(FORM_BODY, null);
        call.getRequest().getHeaders().put("Content-Type", "application/x-www-form-urlencoded");
        assertEquals(ToolArgumentBodyEscaper.BodyKind.FORM, ToolArgumentBodyEscaper.bodyKind(call.getRequest()));
        assertEquals(ToolArgumentBodyEscaper.BodyKind.OTHER, ToolArgumentBodyEscaper.bodyKind(call(FORM_BODY, "text/plain").getRequest()));
    }

    @Test
    void itemsOfAForEachAreEncodedInAFormToo() throws Exception {
        var guard = ToolArgumentBodyEscaper.guard(call("t={item}&role=user", FORM_TYPE), Set.of("items"), Map.of())
                .forIteration("items", "item");
        assertEquals("t=a%26role%3Dadmin&role=user",
                guard.renderBody(new HashMap<>(Map.of("items", List.of("a&role=admin"), "item", "a&role=admin")), RENDER));
    }

    private static final String MULTIPART = "multipart/form-data; boundary=XyZ";

    private static String part(String header, String content) {
        return "--XyZ\r\nContent-Disposition: form-data; " + header + "\r\n\r\n" + content + "\r\n--XyZ--\r\n";
    }

    /** {@code content} is a file's text; its name stands in the header. */
    private static void assertPlacesOfAFile(String body, Function<Map<String, Object>, Object> argument) throws Exception {
        String sent = rendered(MULTIPART, body, "file", argument.apply(Map.of("name", "a.txt", "content", "one\ntwo \"x\"")));
        assertTrue(sent.contains("filename=\"a.txt\"") && sent.contains("\r\n\r\none\ntwo \"x\""), sent);
        for (String name : List.of("a\"; filename=\"b", "a\r\nX-Role: admin")) {
            assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                    () -> rendered(MULTIPART, body, "file", argument.apply(Map.of("name", name, "content", "x"))), body);
        }
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> rendered(MULTIPART, body, "file", argument.apply(Map.of("name", "a", "content", "x\r\n--XyZ\r\n"))), body);
    }

    @Test
    void onlyWhatAPartHeaderPrintsIsHeldToTheHeaderRule() throws Exception {
        for (String body : List.of(part("filename=\"{file.name}\"", "{file.content}"),
                part("filename=\"{data:file.name}\"", "{file.content}"),
                part("filename=\"{file.name ?: 'x'}\"", "{file.content}"),
                part("name=\"f\"{#if file.name}; filename=\"{file.name}\"{/if}", "{file.content}"),
                "{#let f=file}" + part("filename=\"{f.name}\"", "{f.content}") + "{/let}",
                "{#let n=file.name c=file.content}" + part("filename=\"{n}\"", "{c}") + "{/let}",
                "{#with file}" + part("filename=\"{name}\"", "{content}") + "{/with}",
                "{#if file}" + part("filename=\"{file.name}\"", "{file.content}") + "{/if}")) {
            assertPlacesOfAFile(body, file -> file);
        }
        String loop = part("filename=\"{f.name}\"", "{f.content}").replace("--XyZ--\r\n", "");
        assertPlacesOfAFile("{#for f in file}" + loop + "{/for}--XyZ--", List::of);
        assertPlacesOfAFile("{#for f in file}\r\n" + loop + "{/for}--XyZ--", List::of);
        assertPlacesOfAFile("{#each file}" + loop.replace("{f.", "{it.") + "{/each}--XyZ--", List::of);
        assertPlacesOfAFile("{#for f in file.items}" + loop + "{/for}--XyZ--", file -> Map.of("items", List.of(file)));
        assertPlacesOfAFile(loop.replace("{f.", "{file[0].") + "--XyZ--", List::of);
    }

    @Test
    void aHeaderReadThatCannotBeFollowedHoldsTheWholeArgument() {
        Object file = Map.of("name", "a", "content", "one\ntwo");
        for (String header : List.of("filename=\"{file.get('name')}\"", "{#for e in file}{e.key}={e.value}{/for}",
                "{#for v in file.values}{v}{/for}", "filename=\"{str:concat(file.name, 'x')}\"", "{#let v=file.values}{#for x in v}{x}{/for}{/let}",
                "{#for k in data:keys}{k}{/for}")) {
            assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                    () -> rendered(MULTIPART, part(header, "{file.content}"), "file", file), header);
        }
        // The empty line stands in one branch only: what follows may still be a header.
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> rendered(MULTIPART, "--XyZ\r\nA: b\r\n{#if x??}\r\nx{#else}C: {file.content}{/if}", "file", file));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> rendered(MULTIPART, part("name=\"{json:serialize(file)}\"", "x"), "file", file));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> rendered(MULTIPART, "{#let f=file}" + part("name=\"{json:serialize(f)}\"", "x") + "{/let}", "file", Map.of("a", "b")));
    }

    @Test
    void aSerializedLocalVariableIsNotTheArgumentOfTheSameName() throws Exception {
        for (String body : List.of("v={#let q='fixed'}{json:serialize(q)}{/let}", "v={#let o=q}{#let q='fixed'}{json:serialize(q)}{/let}{/let}")) {
            assertEquals("\"fixed\"", formPairs(rendered(FORM_TYPE, body, "q", "changed")).getFirst().getValue(), body);
        }
        assertEquals("\"changed\"",
                formPairs(rendered(FORM_TYPE, "v={#let q='fixed'}{json:serialize(data:q)}{/let}", "q", "changed")).getFirst().getValue());
        assertEquals("{json:serialize(q)}", rendered(FORM_TYPE, "{|{json:serialize(q)}|}{#if q}{/if}", "q", "x"));
        assertEquals("after \"a\"", formPairs(rendered(FORM_TYPE, "v=after {#let q='x'}{/let}{json:serialize(q)}", "q", "a")).getFirst().getValue());
    }

    @Test
    void anObjectsOwnPropertyWinsInsideWith() throws Exception {
        var guard = ToolArgumentBodyEscaper.guard(call("v={#with own}{json:serialize(q)}{/with}", FORM_TYPE), Set.of("q"), Map.of());
        assertEquals("v=\"fixed\"",
                guard.renderBody(new HashMap<>(Map.of("q", "a\"b", "own", Map.of("q", "fixed"))), jsonRender()));
        assertEquals("\"a\\\"b\"",
                formPairs(guard.renderBody(new HashMap<>(Map.of("q", "a\"b", "own", Map.of("z", 1))), jsonRender())).getFirst().getValue());
    }

    @Test
    void anArgumentSerializedByAnotherNameIsEscapedOnceAndWhole() throws Exception {
        String hostile = "a\",\"admin\":\"1&b=2";
        for (String open : List.of("{#let v=q}|v|{/let}", "{#for v in q}|v|{/for}", "{#each q}|it|{/each}", "{#with q}|k|{/with}",
                "{#let q=q}|q|{/let}", "|q.k|", "|q[0]|", "|data:q.k|", "{#for e in q}|e.value|{/for}")) {
            String[] parts = open.split("\\|");
            boolean list = open.contains("#for v") || open.contains("#each") || open.contains("[0]");
            boolean map = open.contains("k|") || open.contains("e.value");
            Object value = list ? List.of(hostile) : map ? Map.of("k", hostile) : hostile;
            String read = "{json:serialize(" + parts[1] + ")}";
            String inner = parts[0] + "{" + '"' + "x" + '"' + ":" + read + "}" + (parts.length > 2 ? parts[2] : "");

            var pairs = formPairs(rendered(FORM_TYPE, "p=" + inner + "&role=user", "q", value));
            assertEquals(2, pairs.size(), open);
            assertEquals(JSON.readTree(toJson(Map.of("x", hostile))), JSON.readTree(pairs.getFirst().getValue()), open);

            var root = xml(rendered("application/xml", "<r>" + inner + "</r>", "q", value));
            assertEquals(JSON.readTree(toJson(Map.of("x", hostile))), JSON.readTree(root.getTextContent()), open);
        }
        assertEquals("{\"k\":[\"a \\\"b\\\"\",5]}", formPairs(rendered(FORM_TYPE, "p={#let v=q}{json:serialize(v)}{/let}", "q",
                Map.of("k", List.of("a \"b\"", 5)))).getFirst().getValue());
    }

    private static final String FILE_PART = "--XyZ\r\nContent-Disposition: form-data; name=\"f\"; filename=\"{file.name}\"\r\n\r\n{file.content}\r\n";
    private static final String TEXT_PART = "--XyZ\r\nContent-Disposition: form-data; name=\"t\"\r\n\r\ntext";

    /**
     * Sends {@code body} with a file whose name and content are given, beside
     * {@code other} data.
     */
    private static String withFile(String body, String name, String content, Map<String, Object> other) throws Exception {
        var guard = ToolArgumentBodyEscaper.guard(call(body, MULTIPART), Set.of("file"), Map.of());
        Map<String, Object> file = Map.of("name", name, "content", content);
        var data = new HashMap<>(other);
        data.put("file", Map.of("name", name, "content", content, "items", List.of(file, file)));
        return guard.renderBody(data, jsonRender());
    }

    @Test
    void everyAlternativeOfASectionStartsWhereTheSectionDoes() throws Exception {
        for (String body : List.of("{#if other??}" + TEXT_PART + "{#else}" + FILE_PART + "{/if}",
                "{#if other??}" + TEXT_PART + "{#else if third??}" + TEXT_PART + "{#else}" + FILE_PART + "{/if}",
                "{#if other??}" + TEXT_PART + "{#else if file.name}" + FILE_PART + "{/if}",
                "{#when kind}{#is 'a'}" + TEXT_PART + "{#is 'b'}" + FILE_PART + "{/when}",
                "{#when kind}\r\n{#is 'a'}" + TEXT_PART + "{#else}" + FILE_PART + "{/when}",
                "{#for x in none.orEmpty}" + TEXT_PART + "{#else}" + FILE_PART + "{/for}",
                "{#if other??}" + TEXT_PART + "\r\n{/if}" + FILE_PART,
                "{#if other??}{#if third??}" + TEXT_PART + "{/if}{#else}" + FILE_PART + "{/if}",
                "{#for f in file.items}" + FILE_PART.replace("{file.", "{f.") + "{/for}",
                "{#if other??}text\r\n{/if}{missing}" + FILE_PART)) {
            Map<String, Object> other = Map.of("kind", "b");
            String sent = withFile(body, "a.txt", "one\r\ntwo \"x\"", other);
            assertTrue(sent.contains("filename=\"a.txt\"\r\n\r\none\r\ntwo \"x\""), body + "\n" + sent);
            for (String name : List.of("a\"\r\nX-Role: \"admin", "a\"; x=\"")) {
                assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> withFile(body, name, "x", other), body);
            }
        }
    }

    @Test
    void afterASectionTheStricterEndCounts() throws Exception {
        String header = "--XyZ\r\nContent-Disposition: form-data; name=\"f\"";
        for (String open : List.of("{#if other??}" + header + "{#else}text{/if}", "{#if other??}text{#else}" + header + "{/if}",
                header + "\r\n{#if other??}\r\n{/if}X-Name: ", header + "{#if other??}\r\n\r\n{#else if third??}\r\n\r\n{/if}",
                "{#if third??}text{#else if other??}" + header + "{/if}", "{#when kind}{#is 'a'}" + header + "{#else}text{/when}",
                "{#for x in none.orEmpty}" + header + "{/for}", "{#for x in none.orEmpty}text{#else}" + header + "{/for}")) {
            assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                    () -> withFile(open + "{file.name}\r\n\r\nx", "a\r\nX-Role: admin", "x", Map.of("kind", "b")), open);
            assertTrue(withFile(open + "{file.name}\r\n\r\n{file.content}", "a.txt", "one\r\ntwo", Map.of("kind", "b")).contains("one\r\ntwo"),
                    open);
        }
        // Every alternative ends its headers: what follows is content.
        assertTrue(
                withFile(header + "{#if other??}\r\n\r\na{#else}\r\n\r\nb{/if}{file.content}", "a", "one\r\ntwo", Map.of()).contains("one\r\ntwo"));
        assertTrue(withFile(header + "\r\n\r\n{file.name} -- {file.content}", "a", "one\r\ntwo", Map.of()).contains("a -- one\r\ntwo"));
        // An empty first value leaves the dashes at the start of the line.
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class,
                () -> withFile(header + "\r\n\r\n{file.name}--{file.content}", "", "XyZ\r\nX-Role: admin", Map.of()));
    }

    private static void assertRefused(String type, String body, Map<String, Object> arguments) {
        var guard = ToolArgumentBodyEscaper.guard(call(body, type), arguments.keySet(), Map.of());
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> guard.renderBody(new HashMap<>(arguments), jsonRender()),
                body + arguments);
    }

    private static void assertSent(String expected, String type, String body, Map<String, Object> arguments, Map<String, Object> other)
            throws Exception {
        var data = new HashMap<>(other);
        data.putAll(arguments);
        assertEquals(expected, ToolArgumentBodyEscaper.guard(call(body, type), arguments.keySet(), Map.of()).renderBody(data, jsonRender()));
    }

    @Test
    void ordinaryDashesInContentAreSentAsTheyAre() throws Exception {
        String markdown = "---\ntitle: \"x\"\n---\n\n-- a\n--- | ---\n--";
        String pem = "-----BEGIN CERTIFICATE-----\r\nMIIB\r\n-----END CERTIFICATE-----\r\n";
        for (String boundary : List.of("XyZ", "----WebKitFormBoundary7MA4", "-----")) {
            String type = "multipart/form-data; boundary=" + boundary;
            String upload = ("--XyZ\r\nContent-Disposition: form-data; name=\"n\"\r\n\r\n{note}\r\n" + FILE_PART.replace("file.name", "name")
                    .replace("file.content", "content") + "--XyZ--\r\n").replace("XyZ", boundary);
            for (String content : boundary.equals("-----") ? List.of(markdown) : List.of(markdown, pem, "-", "--", "")) {
                assertSent(upload.replace("{note}", content).replace("{name}", "a.txt").replace("{content}", content), type, upload,
                        Map.of("note", content, "name", "a.txt", "content", content), Map.of());
            }
        }
        for (String before : List.of("--note\r\n", "---\r\n", "-----BEGIN X-----\r\n", "{|--note|}\r\n")) {
            String body = part("name=\"f\"", before + "{q}\r\n--\r\n{q}");
            assertSent(body.replace("{q}", markdown).replace("{|", "").replace("|}", ""), MULTIPART, body, Map.of("q", markdown), Map.of());
        }
    }

    @Test
    void aValueTakesNoPartInADelimiter() throws Exception {
        String header = "XyZ\r\nContent-Disposition: form-data; name=\"f\"\r\n\r\nx";
        for (String value : List.of("-", "a\r\n-", "a-")) {
            assertRefused(MULTIPART, part("name=\"a\"", "{q}-" + header), Map.of("q", value));
        }
        assertRefused(MULTIPART, part("name=\"a\"", "{q}" + header), Map.of("q", "a\n--"));
        assertRefused(MULTIPART, part("name=\"a\"", "--{q}"), Map.of("q", "XyZ"));
        assertRefused(MULTIPART, part("name=\"a\"", "--X{q}Z"), Map.of("q", "y"));
        assertRefused(MULTIPART, part("name=\"a\"", "-{q}-XyZ"), Map.of("q", ""));
        assertRefused(MULTIPART, part("name=\"a\"", "{q}{r}"), Map.of("q", "--Xy", "r", "Z\r\nX-Role: admin"));
        assertRefused(MULTIPART, part("name=\"a\"", "{#for v in q}{v}{/for}"), Map.of("q", List.of("--", "XyZ")));
        assertRefused(MULTIPART, part("name=\"a\"", "{q}"), Map.of("q", "a\uFDD0b"));
        // The delimiter is the template's; the value before it only ends the line.
        for (String value : List.of("", "a\r\n", "a")) {
            String body = "--XyZ\r\n\r\n{q}--XyZ\r\nX-Name: {n}\r\n\r\nx";
            assertRefused(MULTIPART, body, Map.of("q", value, "n", "a\r\nX-Role: admin"));
            assertSent(body.replace("{q}", value).replace("{n}", "b"), MULTIPART, body, Map.of("q", value, "n", "b"), Map.of());
        }
    }

    @Test
    void longRunsOfDashesAreJudgedInBoundedTime() {
        String type = "multipart/form-data; boundary=----WebKitFormBoundary7MA4";
        String dashes = "-".repeat(400_000);
        String own = "------WebKitFormBoundary7MA4\r\n".repeat(10_000);
        String body = "{q}\r\n{own}";
        assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> assertSent(dashes + "\r\n" + own, type, body, Map.of("q", dashes), Map.of("own", own)));
    }

    @Test
    void aDelimiterFromTheAgentsOwnDataIsKept() throws Exception {
        for (String delimiter : List.of("--{own.b}", "{own.d}")) {
            String body = delimiter + "\r\nX-Name: a\r\n\r\n{q}\r\n" + delimiter + "--";
            assertSent("--XyZ\r\nX-Name: a\r\n\r\none\ntwo\r\n--XyZ--", MULTIPART, body, Map.of("q", "one\ntwo"),
                    Map.of("own", Map.of("b", "XyZ", "d", "--XyZ")));
        }
        assertRefused(MULTIPART, "--{own.b}\r\nX-Name: {q}\r\n\r\nx", Map.of("q", "a\r\nX-Role: admin"));
    }

    @Test
    void withoutTheBoundaryEveryLineOfDashesCounts() throws Exception {
        for (String type : List.of("multipart/form-data", "multipart/form-data; boundary={own.b}", "multipart/form-data; boundary=\"${vars:b}\"")) {
            assertRefused(type, "--b\r\nX-Name: {q}\r\n\r\nx", Map.of("q", "a\"b"));
            assertRefused(type, "--b\r\n\r\n--note {q}", Map.of("q", "a\"b"));
            assertRefused(type, "--b\r\n\r\n{q}-b\r\nX-Name: {n}", Map.of("q", "-", "n", "a\"b"));
            assertRefused(type, "--b\r\n\r\n{q}b\r\nX-Name: {n}", Map.of("q", "--", "n", "a\"b"));
            String body = "--b\r\nX-Name: f\r\n\r\n{q}\r\n--b--";
            for (String value : List.of("a -- \"b\"", "-5", "a--", "")) {
                assertSent(body.replace("{q}", value), type, body, Map.of("q", value), Map.of());
            }
        }
        var templated = call("--{own.b}\r\nX-Name: {q}\r\n\r\nx", MULTIPART);
        templated.getRequest().getHeaders().put("Content-Type", "multipart/form-data; boundary={own.b}");
        assertEquals("--", ToolArgumentBodyEscaper.partDelimiter(templated.getRequest()));
    }

    @Test
    void bodiesWithoutPartsAreNotMarked() throws Exception {
        assertEquals("<r><!-- a -->--x</r>", rendered("application/xml", "<r><!-- a -->--{q}</r>", "q", "x"));
        assertEquals("--a=x", rendered(FORM_TYPE, "--a={q}", "q", "x"));
    }

    @Test
    void aLaterPassOfALoopCanStartInAHeader() throws Exception {
        String loop = "{#for f in file.items}; filename=\"{f.name}\"\r\n\r\n{f.content}\r\n--XyZ\r\nContent-Disposition: form-data; name=\"f\"{/for}";
        assertTrue(withFile(loop, "a.txt", "one\r\ntwo", Map.of()).contains("one\r\ntwo"));
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> withFile(loop, "a\"; x=\"", "x", Map.of()));

        String byDashes = "{#for f in file.items}-XyZ\r\nX-Name: {f.name}\r\n\r\nx\r\n-{/for}";
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> withFile(byDashes, "a\"; x=\"", "x", Map.of()));

        String serialized = "{#for f in file.items}\"{json:serialize(f)}\"\r\n--XyZ\r\nX-Name: {/for}";
        assertThrows(ToolArgumentBodyEscaper.ArgumentRefusedException.class, () -> withFile(serialized, "a", "x", Map.of()));
    }

    @Test
    void manyNestedLoopsAreReadInBoundedTime() {
        var body = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            body.append("{#for a").append(i).append(" in file}-\r\n");
        }
        body.append("{file.name}");
        for (int i = 0; i < 40; i++) {
            body.append("-{/for}\r");
        }
        var read = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> new EncodedBodyTemplate(body.toString(), Set.of("file"), "--"));
        assertEquals(body.toString(), read.template());
    }
}
