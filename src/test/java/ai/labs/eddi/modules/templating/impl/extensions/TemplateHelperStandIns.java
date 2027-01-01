/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.templating.impl.extensions;

import ai.labs.eddi.modules.templating.impl.RuntimeTemplateEngineFactory;
import io.quarkus.qute.Engine;
import io.quarkus.qute.EngineBuilder;
import io.quarkus.qute.EvalContext;
import io.quarkus.qute.NamespaceResolver;
import io.quarkus.qute.Results;
import io.quarkus.qute.ValueResolver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * The runtime template engine with EDDI's helper namespaces, for unit tests.
 * <p>
 * In production the {@code encoder:}, {@code uuidUtils:}, {@code json:} and
 * {@code str:} namespaces and the methods of a string, such as
 * {@code String.replace}, are resolvers Quarkus generates at build time from
 * {@code @TemplateExtension} methods, so a plain
 * {@code Engine.builder().addDefaults()} does not have them and a body using
 * one cannot be rendered in a unit test. The resolvers here dispatch to the
 * same methods ({@link EddiTemplateExtensions},
 * {@link StringTemplateExtensions}); only the dispatch is hand-written. The
 * engine is then restricted by {@link RuntimeTemplateEngineFactory} exactly as
 * the production one is.
 */
public final class TemplateHelperStandIns {

    private TemplateHelperStandIns() {
    }

    /** The restricted runtime engine with the helper namespaces registered. */
    public static Engine runtimeEngine() {
        return RuntimeTemplateEngineFactory.build(source().build(), RuntimeTemplateEngineFactory.Settings.defaults());
    }

    /** What the runtime engine is built from, open for more namespaces. */
    public static EngineBuilder source() {
        return Engine.builder().addDefaults().strictRendering(false)
                .addNamespaceResolver(namespace("encoder"))
                .addNamespaceResolver(namespace("uuidUtils"))
                .addNamespaceResolver(namespace("json"))
                .addNamespaceResolver(namespace("str"))
                .addValueResolver(ValueResolver.builder()
                        .appliesTo(ctx -> ctx.getBase() instanceof String && "replace".equals(ctx.getName()) && ctx.getParams().size() == 2)
                        .resolveAsync(ctx -> evaluate(ctx).thenApply(values -> (Object) StringTemplateExtensions.replace((String) ctx.getBase(),
                                String.valueOf(values.get(0)), String.valueOf(values.get(1)))))
                        .build())
                .addValueResolver(ValueResolver.builder()
                        .appliesTo(ctx -> ctx.getBase() instanceof String && "charAt".equals(ctx.getName()) && ctx.getParams().size() == 1)
                        .resolveAsync(ctx -> evaluate(ctx).thenApply(values -> (Object) StringTemplateExtensions.charAt((String) ctx.getBase(),
                                (Integer) values.get(0))))
                        .build())
                .addValueResolver(ValueResolver.builder()
                        .appliesTo(ctx -> ctx.getBase() instanceof String && "substring".equals(ctx.getName()) && ctx.getParams().size() == 2)
                        .resolveAsync(
                                ctx -> evaluate(ctx).thenApply(values -> (Object) StringTemplateExtensions.substringRange((String) ctx.getBase(),
                                        (Integer) values.get(0), (Integer) values.get(1))))
                        .build());
    }

    private static NamespaceResolver namespace(String namespace) {
        return NamespaceResolver.builder(namespace).resolveAsync(ctx -> evaluate(ctx).thenCompose(values -> {
            Object result = call(namespace, ctx.getName(), values);
            return result == null ? Results.notFound(ctx) : CompletableFuture.completedFuture(result);
        })).build();
    }

    private static Object call(String namespace, String name, List<Object> values) {
        try {
            return switch (namespace + ":" + name) {
                case "encoder:base64" -> EddiTemplateExtensions.base64(text(values, 0));
                case "encoder:base64Url" -> EddiTemplateExtensions.base64Url(text(values, 0));
                case "encoder:base64Mime" -> EddiTemplateExtensions.base64Mime(text(values, 0));
                case "encoder:mimeHeader" -> EddiTemplateExtensions.mimeHeader(text(values, 0));
                case "uuidUtils:generateUUID" -> EddiTemplateExtensions.generateUUID();
                case "json:serialize" -> EddiTemplateExtensions.serialize(values.isEmpty() ? null : values.get(0));
                case "json:deserialize" -> EddiTemplateExtensions.deserialize(text(values, 0));
                case "str:concat" -> {
                    StringBuilder joined = new StringBuilder();
                    values.forEach(joined::append);
                    yield joined.toString();
                }
                default -> null;
            };
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String text(List<Object> values, int index) {
        return String.valueOf(values.get(index));
    }

    private static CompletionStage<List<Object>> evaluate(EvalContext ctx) {
        CompletableFuture<List<Object>> all = CompletableFuture.completedFuture(new ArrayList<>());
        for (var param : ctx.getParams()) {
            all = all.thenCompose(list -> ctx.evaluate(param).thenApply(value -> {
                list.add(value);
                return list;
            }));
        }
        return all;
    }
}
