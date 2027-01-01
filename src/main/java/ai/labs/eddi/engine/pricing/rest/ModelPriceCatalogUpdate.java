/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing.rest;

import ai.labs.eddi.engine.pricing.model.ModelPriceCatalog;
import ai.labs.eddi.engine.pricing.model.ModelPriceEntry;
import ai.labs.eddi.engine.pricing.model.UnpricedPolicy;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * The body of {@code PUT /administration/model-prices}. A PUT replaces the
 * whole catalog, so {@code unpricedPolicy} and {@code entries} are required.
 * They are nullable here so that a body leaving one out can be refused:
 * {@link ModelPriceCatalog}, which also reads stored documents, fills a missing
 * policy with {@code ALLOW} and missing entries with an empty list. Unknown
 * fields ({@code updatedAt}, {@code updatedBy}) are ignored, so a catalog that
 * was read can be sent back as it is.
 *
 * @param revision
 *            the revision the edit was based on; {@code If-Match} wins over it
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ModelPriceCatalogUpdate(long revision, @Schema(required = true) UnpricedPolicy unpricedPolicy,
        @Schema(required = true) List<ModelPriceEntry> entries) {

    /** The required fields this body leaves out. */
    List<String> missingFields() {
        List<String> missing = new ArrayList<>();
        if (unpricedPolicy == null) {
            missing.add("unpricedPolicy");
        }
        if (entries == null) {
            missing.add("entries");
        }
        return missing;
    }

    ModelPriceCatalog toCatalog() {
        return new ModelPriceCatalog(revision, unpricedPolicy, null, null, entries);
    }
}
