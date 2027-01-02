/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs;

import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import ai.labs.eddi.utils.LogSanitizer;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * Refuses a save whose prices are outside {@link ConfiguredPrices}' range. The
 * write of a configuration that exists already ({@link LenientConfigWrite})
 * only logs: the price is then not charged as written.
 */
public final class PriceSaveCheck {

    private static final Logger LOGGER = Logger.getLogger(PriceSaveCheck.class);

    private PriceSaveCheck() {
    }

    /**
     * @throws IllegalArgumentException
     *             naming each field and its range, on an interactive save
     */
    public static void refuseOrWarn(List<String> violations) {
        if (violations.isEmpty()) {
            return;
        }
        String message = String.join("; ", violations);
        if (!LenientConfigWrite.isActive()) {
            throw new IllegalArgumentException(message);
        }
        LOGGER.warnf("Configuration import, sync, upgrade or copy accepted with a price that a new save would refuse and that is not "
                + "charged as written: %s", LogSanitizer.sanitize(message));
    }
}
