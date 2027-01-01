/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.templating.impl;

import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.templating.impl.RuntimeTemplateEngineFactory.RenderDeadline;
import ai.labs.eddi.modules.templating.impl.RuntimeTemplateEngineFactory.Settings;
import ai.labs.eddi.modules.templating.impl.RuntimeTemplateEngineFactory.TemplateLimitExceededException;
import ai.labs.eddi.modules.templating.impl.extensions.TemplateOutputLimit;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.quarkus.qute.Engine;
import io.quarkus.qute.Template;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Qute-based implementation of the EDDI templating engine. Replaces the
 * previous Thymeleaf implementation for native image compatibility.
 *
 * @author ginccc
 */
@ApplicationScoped
public class TemplatingEngine implements ITemplatingEngine {

    /**
     * Matches Qute control characters: {variable}, {#for}, {#if}, {/for}, {!
     * comment !}, {|unparsed|}
     * <p>
     * The unparsed-block opener <code>{|</code> has to be on this list even though
     * it introduces no <em>evaluation</em>: it is still syntax the renderer
     * consumes, so a template whose ONLY marker was an unparsed block skipped
     * processing entirely and shipped its literal <code>{|…|&#125;</code>
     * delimiters onward — visibly, into a system prompt. That made the escape work
     * only by luck: it stripped cleanly whenever something else in the same
     * template happened to trigger a render, and leaked whenever nothing did. The
     * setup wizard concatenates a generated endpoint summary that may legitimately
     * contain no other marker at all — see
     * {@link ai.labs.eddi.modules.templating.TemplateEscaping}.
     */
    private static final Pattern QUTE_CONTROL_PATTERN = Pattern.compile("\\{[a-zA-Z#/!|]");

    /**
     * Upper bound for the recursive escaping of the template data model. Guards
     * against a pathological (or cyclic) structure blowing the stack.
     */
    private static final int MAX_ESCAPE_DEPTH = 20;

    /**
     * Compiled templates, keyed on the template string itself. Templates are
     * immutable and thread-safe once parsed — {@link Template#instance()} creates
     * the per-render state — so the same compiled template is reused across turns
     * and conversations.
     * <p>
     * The cache is deliberately BOUNDED: the keys are agent-authored template
     * strings, which for httpcall bodies and property instructions can embed
     * per-turn content, so an unbounded cache would be a slow memory leak. Sizing
     * follows the sibling factories in {@code modules/llm/impl} (bounded size +
     * idle expiry).
     */
    private final Cache<String, Template> compiledTemplates = Caffeine.newBuilder().maximumSize(1000)
            .expireAfterAccess(Duration.ofMinutes(30)).build();

    /**
     * Compiled templates of {@link #notationSafeEngine}; a template compiled by one
     * engine must not be rendered by the other, so the two caches are separate.
     */
    private final Cache<String, Template> compiledNotationSafeTemplates = Caffeine.newBuilder().maximumSize(1000)
            .expireAfterAccess(Duration.ofMinutes(30)).build();

    private final Engine engine;
    /**
     * Same as {@link #engine}, plus a result mapper that strips expression notation
     * from every substituted value.
     */
    private final Engine notationSafeEngine;
    private final Settings settings;

    /**
     * Production constructor. The injected Quarkus engine is only the SOURCE of
     * EDDI's template extensions; every template is rendered by the restricted
     * engine {@link RuntimeTemplateEngineFactory} builds from it — never by the
     * Quarkus engine itself, whose {@code config:}, {@code inject:} and reflection
     * features must not be reachable from agent configuration.
     */
    @Inject
    public TemplatingEngine(Engine quarkusEngine,
            @ConfigProperty(name = "eddi.templating.max-output-chars", defaultValue = "2000000") int maxOutputChars,
            @ConfigProperty(name = "eddi.templating.max-iterations", defaultValue = "100000") int maxIterations,
            @ConfigProperty(name = "quarkus.qute.strict-rendering", defaultValue = "false") boolean strictRendering,
            @ConfigProperty(name = "quarkus.qute.remove-standalone-lines", defaultValue = "true") boolean removeStandaloneLines,
            @ConfigProperty(name = "quarkus.qute.iteration-metadata-prefix", defaultValue = "<alias_>") String iterationMetadataPrefix,
            @ConfigProperty(name = "quarkus.qute.timeout", defaultValue = "10000") long timeoutMillis) {
        this(quarkusEngine, new Settings(maxOutputChars, maxIterations, strictRendering, removeStandaloneLines, iterationMetadataPrefix,
                timeoutMillis));
        // The string extensions pre-check their result size against the same bound,
        // but Qute invokes them statically — the value has to be published for them.
        TemplateOutputLimit.configure(maxOutputChars);
    }

    /** Restricted engine built from {@code source} with the shipped defaults. */
    public TemplatingEngine(Engine source) {
        this(source, Settings.defaults());
    }

    public TemplatingEngine(Engine source, Settings settings) {
        this.settings = settings;
        this.engine = RuntimeTemplateEngineFactory.build(source, settings);
        this.notationSafeEngine = RuntimeTemplateEngineFactory.buildNotationSafe(source, settings);
    }

    @Override
    public String processTemplate(String template, Map<String, Object> dynamicAttributesMap) throws TemplateEngineException {
        return processTemplate(template, dynamicAttributesMap, TemplateMode.TEXT);
    }

    @Override
    public String processTemplate(String template, Map<String, Object> dynamicAttributesMap, TemplateMode templateMode)
            throws TemplateEngineException {
        return render(engine, compiledTemplates, template, dynamicAttributesMap, templateMode);
    }

    @Override
    public String processExpressionsTemplate(String template, Map<String, Object> dynamicAttributesMap) throws TemplateEngineException {
        return render(notationSafeEngine, compiledNotationSafeTemplates, template, dynamicAttributesMap, TemplateMode.TEXT);
    }

    private String render(Engine renderEngine, Cache<String, Template> cache, String template, Map<String, Object> dynamicAttributesMap,
                          TemplateMode templateMode)
            throws TemplateEngineException {
        try {
            if (template == null || template.isEmpty()) {
                return template;
            }
            if (containsTemplatingControlCharacters(template)) {
                var parsed = cache.get(template, renderEngine::parse);
                var instance = parsed.instance();
                var escapedAttributes = escapeAttributes(dynamicAttributesMap, templateMode);
                if (escapedAttributes != null) {
                    escapedAttributes.forEach(instance::data);
                }
                instance.setAttribute(BoundedLoopSectionHelperFactory.ITERATION_BUDGET_ATTRIBUTE, new AtomicLong());
                RenderDeadline deadline = RenderDeadline.startingNow(settings.timeoutMillis());
                if (deadline != null) {
                    instance.setAttribute(RuntimeTemplateEngineFactory.RENDER_DEADLINE_ATTRIBUTE, deadline);
                }
                var output = new BoundedOutput(settings.maxOutputChars());
                instance.consume(output).toCompletableFuture().get(settings.timeoutMillis(), TimeUnit.MILLISECONDS);
                return output.toString();
            } else {
                return template;
            }
        } catch (Exception | OutOfMemoryError | StackOverflowError e) {
            // An OutOfMemoryError is caught on purpose: it is raised by the render's own
            // allocation (a value the bound did not catch in time), which the unwinding
            // has just released. Letting it escape would fail the turn with no record
            // of which template did it, where a TemplateLimitExceededException — the
            // same class of failure, caught in time — is reported like any other
            // malformed template. Both now are. A StackOverflowError likewise: Qute
            // renders nested sections recursively, so a template nesting a few thousand
            // {#if}s overflows the stack, which has unwound by the time it lands here.
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            Throwable failure = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            String preview = template.length() > 200 ? template.substring(0, 200) + "…" : template;
            // Either may arrive wrapped (CompletionException, Qute's TemplateException),
            // so the chain is searched, not just the top.
            String cause = null;
            for (Throwable t = failure; t != null && cause == null; t = t.getCause()) {
                if (t instanceof OutOfMemoryError) {
                    cause = "the render exhausted the available memory before reaching the limit of " + settings.maxOutputChars()
                            + " characters (eddi.templating.max-output-chars)";
                } else if (t instanceof StackOverflowError) {
                    cause = "the template nests its sections too deeply to render";
                } else if (t instanceof TemplateLimitExceededException) {
                    cause = t.getMessage();
                }
            }
            if (cause == null) {
                cause = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
            }
            String message = "Template rendering failed: " + cause
                    + " | Template preview: " + preview;
            throw new TemplateEngineException(message, failure);
        }
    }

    /**
     * Collects the rendered output and fails the render as soon as it grows past
     * {@code maxChars} ({@code <= 0}: unbounded).
     */
    private static final class BoundedOutput implements Consumer<String> {
        private final StringBuilder output = new StringBuilder();
        private final int maxChars;

        private BoundedOutput(int maxChars) {
            this.maxChars = maxChars;
        }

        @Override
        public void accept(String chunk) {
            if (maxChars > 0 && output.length() + chunk.length() > maxChars) {
                throw new TemplateLimitExceededException(
                        "The rendered template exceeded the limit of " + maxChars + " characters (eddi.templating.max-output-chars)");
            }
            output.append(chunk);
        }

        @Override
        public String toString() {
            return output.toString();
        }
    }

    /**
     * Number of compiled templates currently held by the cache — a diagnostic, and
     * what tests use to prove a template is parsed once and reused.
     */
    public long compiledTemplateCount() {
        compiledTemplates.cleanUp();
        return compiledTemplates.estimatedSize();
    }

    /**
     * Parses {@code template} with the restricted runtime engine, exactly as
     * {@link #processTemplate} would before rendering it, and answers why it does
     * not parse. A string with no template marker is never parsed, as at render
     * time.
     */
    @Override
    public String validateTemplate(String template) {
        if (template == null || template.isEmpty() || !containsTemplatingControlCharacters(template)) {
            return null;
        }
        try {
            engine.parse(template);
            return null;
        } catch (StackOverflowError e) {
            return "the template nests its sections too deeply to parse";
        } catch (Exception e) {
            String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            int lineEnd = message.indexOf('\n');
            return lineEnd > 0 ? message.substring(0, lineEnd) : message;
        }
    }

    /**
     * Reads the compiled template the next render uses, so a text is parsed once.
     */
    @Override
    public boolean readsOtherThan(String template, Set<String> names) {
        if (!containsTemplateExpression(template)) {
            return false;
        }
        try {
            return new TemplateReads(settings.iterationMetadataPrefix()).otherThan(names, compiledTemplates.get(template, engine::parse));
        } catch (RuntimeException | StackOverflowError e) {
            return true;
        }
    }

    private boolean containsTemplatingControlCharacters(String template) {
        return containsTemplateExpression(template);
    }

    /**
     * Whether the text holds a Qute expression or section opener, by the same check
     * the engine itself applies before it renders.
     */
    public static boolean containsTemplateExpression(String template) {
        return template != null && QUTE_CONTROL_PATTERN.matcher(template).find();
    }

    /**
     * Honours {@link TemplateMode} by escaping the <em>data</em> that is about to
     * be substituted into the template — the static template text itself is left
     * alone, which is what makes HTML mode useful (markup in the template stays
     * markup, values coming from conversation memory cannot inject any).
     * <p>
     * Escaping the data rather than relying on Qute's {@code HtmlEscaper} result
     * mapper keeps the guarantee self-contained: the injected {@link Engine} is
     * configured by Quarkus (see {@code quarkus.qute.escape-content-types}) and a
     * security-relevant escape must not depend on external configuration.
     * <p>
     * Covers the EDDI template data model (nested maps, collections and strings —
     * see {@code MemoryItemConverter}). Fields reached by reflection on arbitrary
     * POJOs cannot be intercepted and are left as-is.
     */
    private static Map<String, Object> escapeAttributes(Map<String, Object> dynamicAttributesMap, TemplateMode templateMode) {
        if (dynamicAttributesMap == null || templateMode == null || templateMode == TemplateMode.TEXT) {
            return dynamicAttributesMap;
        }

        var escaped = new LinkedHashMap<String, Object>();
        dynamicAttributesMap.forEach((key, value) -> escaped.put(key, escapeValue(value, templateMode, 1)));
        return escaped;
    }

    private static Object escapeValue(Object value, TemplateMode templateMode, int depth) {
        if (value instanceof String stringValue) {
            return escape(stringValue, templateMode);
        }
        if (depth >= MAX_ESCAPE_DEPTH) {
            return value;
        }
        if (value instanceof Map<?, ?> mapValue) {
            var escaped = new LinkedHashMap<Object, Object>();
            mapValue.forEach((key, nested) -> escaped.put(key, escapeValue(nested, templateMode, depth + 1)));
            return escaped;
        }
        if (value instanceof Collection<?> collectionValue) {
            var escaped = new ArrayList<>(collectionValue.size());
            collectionValue.forEach(nested -> escaped.add(escapeValue(nested, templateMode, depth + 1)));
            return escaped;
        }
        return value;
    }

    private static String escape(String value, TemplateMode templateMode) {
        return switch (templateMode) {
            case HTML -> escapeHtml(value);
            case JAVASCRIPT -> escapeJavaScript(value);
            case TEXT -> value;
        };
    }

    /**
     * Same replacement set as Qute's {@code HtmlEscaper}, so HTML-mode output is
     * indistinguishable from natively escaped Qute output.
     */
    private static String escapeHtml(String value) {
        StringBuilder escaped = null;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            String replacement = switch (c) {
                case '"' -> "&quot;";
                case '\'' -> "&#39;";
                case '&' -> "&amp;";
                case '<' -> "&lt;";
                case '>' -> "&gt;";
                default -> null;
            };

            if (replacement == null) {
                if (escaped != null) {
                    escaped.append(c);
                }
            } else {
                if (escaped == null) {
                    escaped = new StringBuilder(value.length() + 16);
                    escaped.append(value, 0, i);
                }
                escaped.append(replacement);
            }
        }

        return escaped == null ? value : escaped.toString();
    }

    /**
     * Conservative JavaScript string-literal escaping (OWASP): everything that is
     * not alphanumeric is hex-encoded, so a value can never break out of the
     * literal it is substituted into, whichever quoting style the template uses.
     */
    private static String escapeJavaScript(String value) {
        var escaped = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                escaped.append(c);
            } else if (c < 256) {
                escaped.append(String.format("\\x%02X", (int) c));
            } else {
                escaped.append(String.format("\\u%04X", (int) c));
            }
        }

        return escaped.toString();
    }
}
