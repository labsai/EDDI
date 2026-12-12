/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.serialization;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/**
 * The Jackson 2 {@link ObjectMapper} that EDDI's own code injects.
 * <p>
 * Quarkus 3 produced this bean. Quarkus 4 moved to Jackson 3 and produces only
 * a {@code tools.jackson.databind.json.JsonMapper}, which REST serialization
 * uses (configured by {@link RestJsonMapperCustomizer}). EDDI's code is still
 * on Jackson 2, so it gets its mapper from here, built exactly as Quarkus 3
 * built it with EDDI's settings:
 * <ul>
 * <li>{@code FAIL_ON_UNKNOWN_PROPERTIES} off, which was Quarkus'
 * {@code quarkus.jackson.fail-on-unknown-properties=false} default. Every other
 * {@code quarkus.jackson.*} value EDDI relied on matched Jackson 2's own
 * default ({@code write-dates-as-timestamps=true}, UTC);</li>
 * <li>{@link SerializationCustomizer#customize}, the shared EDDI recipe plus
 * the REST-only {@code Instant} format, as before;</li>
 * <li>the three modules Quarkus 3 registered whenever they were on the
 * classpath: {@link JavaTimeModule}, {@link Jdk8Module} and
 * {@link ParameterNamesModule}.</li>
 * </ul>
 * This producer goes away when EDDI's code moves to Jackson 3 (see
 * {@code planning/quarkus-4-upgrade-plan.md} §4). Until then
 * {@code JsonMapperParityTest} keeps it and the REST mapper writing identical
 * JSON.
 */
@Singleton
public class Jackson2ObjectMapperProducer {

    @Produces
    @Singleton
    public ObjectMapper objectMapper(SerializationCustomizer customizer) {
        return build(customizer);
    }

    /** The mapper as produced, for tests that build it without a container. */
    public static ObjectMapper build(SerializationCustomizer customizer) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        customizer.customize(mapper);
        mapper.registerModule(new JavaTimeModule());
        mapper.registerModule(new Jdk8Module());
        mapper.registerModule(new ParameterNamesModule());
        return mapper;
    }
}
