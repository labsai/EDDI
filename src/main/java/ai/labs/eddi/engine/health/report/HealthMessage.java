/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.report;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;

/**
 * One translatable part of a hint: a {@link HealthMessageCode} name and its
 * parameters.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record HealthMessage(String code, Map<String, Object> params) {

    public HealthMessage {
        params = params == null ? Map.of() : Map.copyOf(params);
    }

    public static HealthMessage of(HealthMessageCode code) {
        return new HealthMessage(code.name(), Map.of());
    }

    public static HealthMessage of(HealthMessageCode code, Map<String, Object> params) {
        return new HealthMessage(code.name(), params);
    }
}
