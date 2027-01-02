/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.modules.apicalls.impl.ToolArgumentBodyEscaper.ArgumentRefusedException;
import ai.labs.eddi.modules.templating.impl.RuntimeTemplateEngineFactory;
import ai.labs.eddi.modules.templating.impl.extensions.TemplateHelperStandIns;
import ai.labs.eddi.secrets.sanitize.ConfiguredBodyMask;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.qute.Engine;
import io.quarkus.qute.NamespaceResolver;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Text a body template <em>computes</em> — an argument run through
 * {@code encoder:}, a random id — is not the same in the guard's two renders,
 * although no argument left its place. The structural check must tell that from
 * an argument that did.
 * <p>
 * Rendered through the restricted runtime engine with EDDI's helper namespaces,
 * not a bare Qute engine: the bodies below do not render without them.
 */
class ToolArgumentBodyEscaperDerivedTextTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Engine ENGINE = TemplateHelperStandIns.runtimeEngine();
    private static final ToolArgumentBodyEscaper.Renderer RENDER = (template, data) -> ENGINE.parse(template).data(data).render();
    private static final Path GMAIL_TOOLS = Path
            .of("docs/agent-configs/google-workspace-tools/bbb000000000000000000001/1/bbb000000000000000000003.httpcalls.json");

    // ------------------------------------------------- derived and random text

    @Test
    void theShippedGmailDraftBodyIsSentForOrdinaryMail() throws Exception {
        String body = shippedBody("createDraft");
        var guard = guard(body, Set.of("to", "subject", "body"));
        Map<String, Object> mail = new LinkedHashMap<>();
        mail.put("to", "alice@example.com, Bob <bob@example.com>");
        mail.put("subject", "Re: Q3 numbers, final");
        mail.put("body", "Hi Bob,\nsee you at 10:30.\n\n\"Quoted\" {braces} [brackets] and a $ sign.");

        guard.validate(mail);
        JsonNode sent = JSON.readTree(guard.renderBody(mail, RENDER));

        assertEquals(1, sent.size(), sent.toString());
        assertEquals(1, sent.get("message").size(), sent.toString());
        String mime = new String(Base64.getUrlDecoder().decode(sent.get("message").get("raw").asText()), StandardCharsets.UTF_8);
        assertTrue(mime.startsWith("To: alice@example.com, Bob <bob@example.com>\r\nSubject: =?UTF-8?B?"), mime);
        String encodedText = mime.substring(mime.indexOf("\r\n\r\n") + 4);
        assertEquals(mail.get("body"), new String(Base64.getMimeDecoder().decode(encodedText), StandardCharsets.UTF_8));
    }

    @Test
    void aRandomIdInAStringIsSentAndTheArgumentBesideItStaysEscaped() throws Exception {
        var guard = guard("{\"idempotencyKey\":\"{uuidUtils:generateUUID()}\",\"name\":\"{name}\"}", Set.of("name"));
        String hostile = "x\",\"role\":\"admin";

        JsonNode sent = JSON.readTree(guard.renderBody(Map.of("name", hostile), RENDER));

        assertEquals(2, sent.size(), sent.toString());
        assertEquals(hostile, sent.get("name").asText());
        assertTrue(sent.get("idempotencyKey").asText().matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"), sent.toString());
    }

    @Test
    void aSerialisedRandomIdOutsideAStringIsSent() throws Exception {
        var guard = guard("{\"id\":{json:serialize(uuidUtils:generateUUID())},\"name\":\"{name}\"}", Set.of("name"));

        JsonNode sent = JSON.readTree(guard.renderBody(Map.of("name", "a, b: c"), RENDER));

        assertEquals(2, sent.size(), sent.toString());
        assertTrue(sent.get("id").isTextual(), sent.toString());
        assertEquals("a, b: c", sent.get("name").asText());
    }

    @Test
    void anEncodedArgumentInAStringIsSentForAValueWithPunctuation() throws Exception {
        String body = "{\"token\":\"{encoder:base64(name)}\",\"n\":1}";
        var guard = guard(body, Set.of("name"));

        // "token" is a credential name, so the value is marked until it is sent.
        JsonNode sent = JSON.readTree(ConfiguredBodyMask.of(body).sent(guard.renderBody(Map.of("name", "a, b: c"), RENDER), "the call"));

        assertEquals(2, sent.size(), sent.toString());
        assertEquals("a, b: c", new String(Base64.getDecoder().decode(sent.get("token").asText()), StandardCharsets.UTF_8));
    }

    @Test
    void aSerialisedArgumentAsAnObjectKeyIsSentAsOneKey() throws Exception {
        var guard = guard("{\n{json:serialize(key)}:\"{note}\"\n}", Set.of("key", "note"));

        JsonNode sent = JSON.readTree(guard.renderBody(Map.of("key", "label", "note", "hi"), RENDER));

        assertEquals(1, sent.size(), sent.toString());
        assertEquals("hi", sent.get("label").asText());
        // a key that tries to close itself and add a field is only ever one escaped key
        String hostile = "x\":\"y\",\"role\":\"admin";
        JsonNode escaped = JSON.readTree(guard.renderBody(Map.of("key", hostile, "note", "hi"), RENDER));
        assertEquals(1, escaped.size(), escaped.toString());
        assertEquals("hi", escaped.get(hostile).asText());
    }

    @Test
    void aSerialisedValueSplicedIntoAStringIsStillRefused() {
        // Not a slot: inside a string the serialiser's own quotes end the string.
        var guard = guard("{\"a\":\"{json:serialize(encoder:base64(name))}\"}", Set.of("name"));

        assertThrows(ArgumentRefusedException.class, () -> guard.renderBody(Map.of("name", "a, b: c"), RENDER));
    }

    @Test
    void aSerialisedValueNextToOtherBareTextIsStillRefused() {
        // One value at the slot, not a value and something more.
        var guard = guard("{\"a\":{json:serialize(name)}{name ?: 0}}", Set.of("name"));

        assertThrows(ArgumentRefusedException.class, () -> guard.renderBody(Map.of("name", "1,\"role\":\"admin\""), RENDER));
    }

    @Test
    void helperTextThatLeavesItsStringIsRefused() {
        // A helper that undid the escaping would print the argument's quote. No
        // shipped helper does; the check must not depend on that. The value is plain
        // letters and digits, so both renders hold the same text: before the helper's
        // span was judged as one string leaf, the two trees matched and the body went
        // out with the second field.
        Engine source = Engine.builder().addDefaults().strictRendering(false)
                .addNamespaceResolver(NamespaceResolver.builder("encoder").resolveAsync(ctx -> ctx.evaluate(ctx.getParams().getFirst())
                        .thenCompose(value -> CompletableFuture.completedFuture((Object) new String(
                                Base64.getDecoder().decode(String.valueOf(value)), StandardCharsets.UTF_8))))
                        .build())
                .build();
        Engine engine = RuntimeTemplateEngineFactory.build(source, RuntimeTemplateEngineFactory.Settings.defaults());
        ToolArgumentBodyEscaper.Renderer render = (template, data) -> engine.parse(template).data(data).render();
        var guard = guard("{\"a\":\"{encoder:decode(name)}\"}", Set.of("name"));
        String smuggle = Base64.getEncoder().withoutPadding().encodeToString("x\",\"role\":\"admin".getBytes(StandardCharsets.UTF_8));
        assertTrue(ToolArgumentBodyEscaper.isStructureFree(smuggle), "the fixture must pass as a plain value: " + smuggle);

        assertThrows(ArgumentRefusedException.class, () -> guard.renderBody(Map.of("name", smuggle), render));
    }

    @Test
    void authorTextStillHasToBeTheSameInBothRenders() {
        // The relaxation is for the marked tag only. A branch an argument switches
        // still changes an author-written leaf, and is still refused.
        var guard = guard("{\"id\":\"{uuidUtils:generateUUID()}\",\"role\":\"{#if mode == 'a,b'}admin{#else}user{/if}\"}", Set.of("mode"));

        assertThrows(ArgumentRefusedException.class, () -> guard.renderBody(Map.of("mode", "a,b"), RENDER));
    }

    @Test
    void noArgumentCanSpellAMarkOfTheInertRender() {
        for (int c = 0xE000; c <= 0xF8FF; c += 0x10) {
            assertFalse(ToolArgumentBodyEscaper.isStructureFree("a" + (char) c), "U+" + Integer.toHexString(c));
        }
        assertFalse(ToolArgumentBodyEscaper.isStructureFree(String.valueOf((char) 0xF8F0)));
        assertFalse(ToolArgumentBodyEscaper.isStructureFree(String.valueOf((char) 0xF8F3)));
        assertFalse(ToolArgumentBodyEscaper.isStructureFree(String.valueOf((char) 0xF8FF)));
    }

    // ------------------------------------------- model-chosen argument names

    @Test
    void aDottedArgumentNameDoesNotRedirectASerialisedAuthorExpression() throws Exception {
        // An untyped call: the model picks the keys. "properties.userId" matched the
        // author's own expression whole and turned it into a read of
        // eddiJsonRaw_properties, which the model supplied as a second argument.
        String body = "{\"userId\":{json:serialize(properties.userId)},\"note\":{json:serialize(note)}}";
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("properties", Map.of("userId", "alice"));
        data.put("note", "hi");
        data.put("properties.userId", "x");
        data.put("eddiJsonRaw_properties", Map.of("userId", "victim"));
        var guard = guard(body, Set.of("note", "properties.userId", "eddiJsonRaw_properties"));

        JsonNode sent = JSON.readTree(guard.renderBody(data, RENDER));

        assertEquals("alice", sent.get("userId").asText(), sent.toString());
        assertEquals("hi", sent.get("note").asText());
    }

    @Test
    void aDottedArgumentNameDoesNotRedirectABareAuthorExpression() throws Exception {
        String body = "{\"tenant\":{properties.tenantId},\"note\":\"{note}\"}";
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("properties", Map.of("tenantId", 7));
        data.put("note", "hi");
        data.put("properties.tenantId", "x");
        data.put("eddiJsonVal_properties", Map.of("tenantId", 42));
        var guard = guard(body, Set.of("note", "properties.tenantId", "eddiJsonVal_properties"));

        JsonNode sent = JSON.readTree(guard.renderBody(data, RENDER));

        assertEquals(7, sent.get("tenant").asInt(), sent.toString());
    }

    @Test
    void anArgumentNameThatIsNotOneIdentifierIsNeverRewritten() {
        String body = "{\"a\":{properties.userId},\"b\":{json:serialize(properties.userId)},\"c\":{properties  }}";
        for (String name : Set.of("properties.userId", "properties ", "properties.userId)", "properties[0]", "a:b")) {
            var analysis = ToolArgumentBodyEscaper.analyse(body, Set.of(name, "note"));
            assertEquals(body, analysis.rewritten(), "'" + name + "' is not a name a template reads");
            assertTrue(analysis.bare().isEmpty() && analysis.raw().isEmpty(), name);
        }
        // A hyphenated name is one identifier to Qute and keeps working.
        assertNotEquals("{\"n\":{order-items}}", ToolArgumentBodyEscaper.analyse("{\"n\":{order-items}}", Set.of("order-items")).rewritten());
    }

    @Test
    void anArgumentNamedLikeTheGuardsOwnBindingsIsNotAnArgument() throws Exception {
        // The guard's own entry wins for a real argument, and a key spelled like one
        // never reaches the render, whatever the template spells.
        Map<String, Object> data = new HashMap<>();
        data.put("name", "benign");
        data.put("eddiJsonVal_name", "1,\"role\":\"admin\"");
        data.put("eddiJsonRaw_other", "raw\"text");
        var guard = guard("{\"name\":{name},\"other\":\"{eddiJsonRaw_other}\"}", Set.of("name", "eddiJsonVal_name", "eddiJsonRaw_other"));

        JsonNode sent = JSON.readTree(guard.renderBody(data, RENDER));

        assertEquals("benign", sent.get("name").asText(), sent.toString());
        assertEquals("", sent.get("other").asText(), "a reserved key is not template data in a guarded render: " + sent);
        assertFalse(guard.argumentNames().contains("eddiJsonVal_name") || guard.argumentNames().contains("eddiJsonRaw_other"));
    }

    // ------------------------------------------------------------- helpers

    private static String shippedBody(String toolName) throws Exception {
        JsonNode config = JSON.readTree(Files.readString(GMAIL_TOOLS));
        for (JsonNode call : config.get("httpCalls")) {
            if (toolName.equals(call.get("name").asText())) {
                assertEquals("application/json", call.get("request").get("contentType").asText());
                return call.get("request").get("body").asText();
            }
        }
        throw new IllegalStateException("no tool '" + toolName + "' in " + GMAIL_TOOLS);
    }

    private static ToolArgumentBodyEscaper.Guard guard(String body, Set<String> names) {
        var request = new Request();
        request.setMethod("post");
        request.setPath("/x");
        request.setContentType("application/json");
        request.setBody(body);
        request.setHeaders(new HashMap<>());
        var call = new ApiCall();
        call.setName("c");
        call.setRequest(request);
        return ToolArgumentBodyEscaper.guard(call, names, Map.of());
    }
}
