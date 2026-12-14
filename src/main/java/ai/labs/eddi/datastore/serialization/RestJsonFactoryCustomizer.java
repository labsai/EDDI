/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.serialization;

import io.quarkus.jackson.JsonFactoryBuilderCustomizer;
import jakarta.inject.Singleton;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.json.JsonFactoryBuilder;
import tools.jackson.core.json.JsonWriteFeature;

/**
 * The stream-level half of {@link RestJsonMapperCustomizer}: the Jackson 3
 * token factory behind REST serialization, set back to what Jackson 2 did.
 * <ul>
 * <li><b>{@code /} is not escaped.</b> Jackson 3 writes it as {@code \/} by
 * default, so every URL in a response would change byte for byte.</li>
 * <li><b>Surrogate pairs are written as Jackson 2 wrote them.</b></li>
 * <li><b>The read limits stay where they were.</b> Jackson 3 halves the nesting
 * limit to 500 and raises the string limit to 100 MB; Jackson 2 had 1000 and 20
 * MB. The string limit is a memory bound on request bodies, so it is not
 * widened by an upgrade.</li>
 * </ul>
 * This deliberately does not call the factory's {@code configureForJackson2()}:
 * that also swaps the buffer recycler pool, replacing the Vert.x-aware pool
 * Quarkus installs.
 */
@Singleton
public class RestJsonFactoryCustomizer implements JsonFactoryBuilderCustomizer {

    /** Jackson 2's default nesting limit, for both reading and writing. */
    static final int JACKSON2_MAX_NESTING_DEPTH = 1000;

    /** Jackson 2's default maximum length of a single string value. */
    static final int JACKSON2_MAX_STRING_LENGTH = 20_000_000;

    @Override
    public void customize(JsonFactoryBuilder builder) {
        builder.disable(JsonWriteFeature.ESCAPE_FORWARD_SLASHES);
        builder.disable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8);
        builder.streamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(JACKSON2_MAX_NESTING_DEPTH)
                .maxStringLength(JACKSON2_MAX_STRING_LENGTH)
                .build());
        builder.streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(JACKSON2_MAX_NESTING_DEPTH).build());
    }

    @Override
    public int priority() {
        return MINIMUM_PRIORITY;
    }
}
