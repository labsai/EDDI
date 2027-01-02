/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.pricing;

import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Publishes the operator's limits on what an agent's author can have charged:
 * the highest price a configuration may set ({@link ConfiguredPrices}) and the
 * most tokens one call is charged for ({@link ReportedUsage}).
 */
@Startup
@ApplicationScoped
public class PricingLimitsConfig {

    @Inject
    @ConfigProperty(name = "eddi.llm.pricing.max-configured-price-per-1m", defaultValue = "1000")
    double maxPricePerMillionTokens;

    @Inject
    @ConfigProperty(name = "eddi.llm.pricing.max-configured-price-per-unit", defaultValue = "10")
    double maxPricePerUnit;

    @Inject
    @ConfigProperty(name = "eddi.llm.pricing.max-input-tokens-per-call", defaultValue = "2000000")
    int maxInputTokensPerCall;

    @Inject
    @ConfigProperty(name = "eddi.llm.pricing.max-output-tokens-per-call", defaultValue = "1000000")
    int maxOutputTokensPerCall;

    @PostConstruct
    void publish() {
        ConfiguredPrices.setMaximums(maxPricePerMillionTokens, maxPricePerUnit);
        ReportedUsage.setMaximums(maxInputTokensPerCall, maxOutputTokensPerCall);
    }
}
