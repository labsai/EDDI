/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.serialization;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.jackson.JsonMapperBuilderCustomizer;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.ConstructorDetector;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

/**
 * Keeps the REST wire format what it was on Jackson 2.
 * <p>
 * Quarkus 4 serializes every REST body with a Jackson 3 {@code JsonMapper}.
 * Jackson 3 changed many defaults: it sorts properties alphabetically, writes
 * enums with {@code toString()}, rejects {@code null} for a primitive and
 * trailing tokens, detects constructor parameter names, and more. Quarkus
 * restores only two of them. A client that worked against EDDI on Quarkus 3
 * must see the same JSON, so this customizer runs <em>last</em>
 * ({@link #MINIMUM_PRIORITY}, after Quarkus' {@code quarkus.jackson.*}
 * customizer and the module registrations) and applies:
 * <ol>
 * <li>{@code configureForJackson2()}: Jackson 3's own switch back to every
 * Jackson 2 default it changed;</li>
 * <li>what Quarkus 3 added on top: {@code FAIL_ON_UNKNOWN_PROPERTIES} off, and
 * constructor parameter names detected the way Quarkus 3's
 * {@code ParameterNamesModule} detected them, plus
 * {@code DEFAULT_VIEW_INCLUSION}, which {@code configureForJackson2()} leaves
 * at Jackson 3's value;</li>
 * <li>EDDI's own recipe, as {@link SerializationCustomizer} applies it to the
 * Jackson 2 mappers: {@code NON_NULL}, no {@code FAIL_ON_EMPTY_BEANS},
 * {@code json.prettyPrint}, and {@code Instant} as an ISO-8601 string (REST
 * only; see the comment in {@code SerializationCustomizer#customize}).</li>
 * </ol>
 * Stream-level limits and output escaping are restored by
 * {@link RestJsonFactoryCustomizer}. Adopting a stricter Jackson 3 default (for
 * example rejecting trailing tokens) is a deliberate API change, made here with
 * a release note, never a side effect of an upgrade.
 * {@code JsonMapperParityTest} pins this mapper to the Jackson 2 one byte for
 * byte.
 */
@Singleton
public class RestJsonMapperCustomizer implements JsonMapperBuilderCustomizer {

    private final boolean prettyPrint;

    @Inject
    public RestJsonMapperCustomizer(@ConfigProperty(name = "json.prettyPrint") Boolean prettyPrint) {
        this.prettyPrint = Boolean.TRUE.equals(prettyPrint);
    }

    @Override
    public void customize(JsonMapper.Builder builder) {
        builder.configureForJackson2();

        builder.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        // Constructor parameter names, as ParameterNamesModule gave Quarkus 3's mapper,
        // for @JsonCreator constructors without @JsonProperty names. But never an
        // unannotated multi-argument constructor while a no-arg one exists: Jackson 2
        // did not use those, and PropertyInstruction (a no-arg constructor beside an
        // all-fields one) would otherwise be built through the all-fields constructor,
        // turning every field the JSON omits into null instead of its default.
        builder.enable(MapperFeature.DETECT_PARAMETER_NAMES);
        builder.constructorDetector(ConstructorDetector.DEFAULT.withAllowImplicitWithDefaultConstructor(false));
        builder.enable(MapperFeature.DEFAULT_VIEW_INCLUSION);

        // Jackson 2's setDefaultPropertyInclusion(NON_NULL) sets the content inclusion
        // too, which drops null values inside a Map as well.
        builder.changeDefaultPropertyInclusion(
                inclusion -> inclusion.withValueInclusion(JsonInclude.Include.NON_NULL).withContentInclusion(JsonInclude.Include.NON_NULL));
        builder.configure(SerializationFeature.INDENT_OUTPUT, prettyPrint);
        builder.disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
        builder.enable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS);
        // Jackson 2 trees (JsonNode) still appear in REST models; Jackson 3 cannot
        // read or write them on its own.
        builder.addModule(Jackson2TreeModule.create());
        builder.withConfigOverride(Instant.class, override -> override.setFormat(JsonFormat.Value.forShape(JsonFormat.Shape.STRING)));
    }

    @Override
    public int priority() {
        return MINIMUM_PRIORITY;
    }
}
