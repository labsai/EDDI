/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.templating.impl;

import ai.labs.eddi.modules.templating.impl.RuntimeTemplateEngineFactory.TemplateLimitExceededException;
import com.fasterxml.jackson.annotation.JsonValue;
import io.quarkus.qute.EvalContext;
import io.quarkus.qute.NamespaceResolver;
import io.quarkus.qute.ValueResolver;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Lets a {@code ${namespace:...}} reference survive Qute templating unchanged,
 * so the resolver that owns it can handle it afterwards.
 * <p>
 * Apicall values — URL, headers, body, query parameters — are templated
 * <em>before</em> the global-variable, vault, caller-identity and connection
 * resolvers run ({@code ApiCallExecutor#buildRequest}). Qute parses
 * {@code {vault:key}} as a namespaced expression, and an unresolvable namespace
 * is a hard rendering failure regardless of {@code strictRendering} — so
 * without a pass-through every such reference failed the whole call with "No
 * namespace resolver found for [vault]" and never reached its resolver.
 * <p>
 * A subclass emits the placeholder back verbatim. It resolves <b>nothing</b>
 * itself: the value it returns is the literal {@code {namespace:name}}, never a
 * secret, and the {@code $} in front of it is literal template text Qute has
 * already emitted.
 * <p>
 * A dot in the name needs a second step. Qute reads {@code {vault:setup.key}}
 * as the namespace expression {@code vault:setup} followed by the property
 * {@code key} of its value. So this resolver returns a {@link Reference} and
 * not a plain string, and {@link DottedNames} answers each further segment with
 * the reference extended by it. Without that the reference rendered empty and
 * the header went out as {@code "Bearer $"}. Qute drops an empty segment, so a
 * name with two dots in a row, or one at either end, does not come back as
 * written; {@code ConfigReferenceGuard} then refuses the call, because the
 * configuration does not hold the reference that was rendered.
 * <p>
 * Letting a reference through templating is only safe together with the guard
 * in {@code ApiCallExecutor}: a reference is resolved where the agent
 * configuration wrote it, never where conversation data put it (see
 * {@code ConfigReferenceGuard}). And the executor redacts the plaintexts it
 * substituted from everything it records about the request.
 */
public abstract class ReferencePassThroughNamespaceResolver implements NamespaceResolver {

    private final String namespace;

    protected ReferencePassThroughNamespaceResolver(String namespace) {
        this.namespace = namespace;
    }

    @Override
    public String getNamespace() {
        return namespace;
    }

    @Override
    public CompletionStage<Object> resolve(EvalContext context) {
        return CompletableFuture.completedFuture(new Reference(namespace + ":" + context.getName()));
    }

    /**
     * A reference on its way through the template, {@code vault:setup.key}. Renders
     * as it was written, without the {@code $}.
     */
    record Reference(String body) {
        @Override
        @JsonValue
        public String toString() {
            return "{" + body + "}";
        }
    }

    /**
     * Reads the segments of a dotted name after the first. Registered by
     * {@link RuntimeTemplateEngineFactory}, ahead of every other resolver: a
     * segment may be called {@code raw}, {@code size} or {@code class} and is still
     * part of the name.
     */
    static final class DottedNames implements ValueResolver {
        /** Tenant and name are at most 128 characters each in the vault. */
        static final int MAX_LENGTH = 512;

        @Override
        public int getPriority() {
            return Integer.MAX_VALUE;
        }

        @Override
        public boolean appliesTo(EvalContext context) {
            // With parameters it is an operator of an expression ("vault:a ?: 'b'").
            return context.getBase() instanceof Reference && context.getParams().isEmpty();
        }

        @Override
        public CompletionStage<Object> resolve(EvalContext context) {
            String body = ((Reference) context.getBase()).body() + "." + context.getName();
            if (body.length() > MAX_LENGTH) {
                // Each segment copies the name so far, so an unbounded one costs the square
                // of its length.
                return CompletableFuture.failedFuture(new TemplateLimitExceededException(
                        "A reference in a template is longer than " + MAX_LENGTH + " characters, which no vault key, variable or connection is."));
            }
            return CompletableFuture.completedFuture(new Reference(body));
        }
    }
}
