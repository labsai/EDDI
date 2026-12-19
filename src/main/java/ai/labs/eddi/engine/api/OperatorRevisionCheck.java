/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.api;

import ai.labs.eddi.configs.variables.IGlobalVariableStore;
import ai.labs.eddi.configs.variables.model.GlobalVariable;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.OptionalInt;

/**
 * Warns at startup when the Platform Operator on this deployment is older than
 * the Manager this build ships.
 * <p>
 * The operator is provisioned by the Manager, and everything the Manager bakes
 * into it — its instructions, its tool allow-list, its approval gate — is a
 * snapshot taken at activation. Upgrading EDDI upgrades the Manager but not the
 * operator it built, so without this an operator activated months ago keeps
 * running on months-old instructions and nothing anywhere says so. The Manager
 * shows the same notice on its own screens; this is the half an operator of the
 * <em>deployment</em> sees, in the log, without opening the UI.
 * <p>
 * Both halves compute one number: {@code baseRevision} from
 * {@code ui/manager/src/lib/operator/operator-revision.json} plus the number of
 * revision notes in {@code ui/manager/src/lib/operator/revisions/} (one file
 * per operator change, so concurrent pull requests never edit the same line).
 * The Maven build copies the JSON onto this classpath as
 * {@value #REVISION_RESOURCE} and writes the note file names, one per line, to
 * {@value #NOTES_RESOURCE}. The Manager stamps the revision it provisioned into
 * the {@value #OPERATOR_VARIABLE} global variable, which is compared here.
 * <p>
 * Purely advisory and never fatal: the check runs off the startup thread, and a
 * missing file (a build that did not run Maven's resource steps), an unreadable
 * variable or a store that is not up yet each end in a DEBUG line, not a failed
 * boot.
 *
 * @since 6.5.0
 */
@ApplicationScoped
public class OperatorRevisionCheck {

    private static final Logger LOGGER = Logger.getLogger(OperatorRevisionCheck.class);

    /** Where the Maven build puts the Manager's revision file (see pom.xml). */
    static final String REVISION_RESOURCE = "eddi-manager/operator-revision.json";

    /** The revision notes Maven listed, one file name per line (see pom.xml). */
    static final String NOTES_RESOURCE = "eddi-manager/operator-revision-notes.txt";

    /** The global variable the Manager keeps the operator's configuration in. */
    public static final String OPERATOR_VARIABLE = "platform.operator";

    /**
     * What a check concluded. Returned rather than only logged, so it can be
     * tested.
     */
    enum Outcome {
        /**
         * This build carries no revision file or no note list — nothing to compare
         * against.
         */
        NO_MANIFEST,
        /** No operator has been set up, or its configuration cannot be read. */
        NOT_CONFIGURED,
        /**
         * An operator is configured but switched off; activating it builds the current
         * one.
         */
        NOT_ACTIVE,
        /** The running operator was provisioned by this revision or a later one. */
        CURRENT,
        /** The running operator predates this build's Manager. */
        OUTDATED
    }

    private final IGlobalVariableStore variableStore;
    private final ObjectMapper objectMapper;

    @Inject
    public OperatorRevisionCheck(IGlobalVariableStore variableStore, ObjectMapper objectMapper) {
        this.variableStore = variableStore;
        this.objectMapper = objectMapper;
    }

    // CDI requires the @Observes parameter for event discovery; not read directly
    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:OperatorRevisionCheck.onStart", () -> onStartBound(event));
    }

    private void onStartBound(StartupEvent event) {
        // Off the startup thread: a read of the variable store must never delay or
        // fail the boot for what is only a recommendation.
        // Carries the startup binding onto the worker thread, which does not inherit
        // it.
        Runnable worker = OrgPropagation.wrap(() -> {
            try {
                check();
            } catch (RuntimeException e) {
                LOGGER.debugf(e, "[OPERATOR] Could not check the Platform Operator's revision: %s", e.getMessage());
            }
        });
        Thread.ofVirtual().name("operator-revision-check").start(worker);
    }

    /**
     * Compares the deployed operator's recorded revision with the one this build
     * ships, and logs a WARN when the operator is older.
     *
     * @return what was concluded; every outcome but {@link Outcome#OUTDATED} is
     *         logged at DEBUG only
     */
    Outcome check() {
        OptionalInt shipped = shippedRevision();
        if (shipped.isEmpty()) {
            LOGGER.debugf("[OPERATOR] %s or %s is not on the classpath; skipping the revision check.", REVISION_RESOURCE,
                    NOTES_RESOURCE);
            return Outcome.NO_MANIFEST;
        }

        GlobalVariable variable = variableStore.get(GlobalVariable.DEFAULT_TENANT, OPERATOR_VARIABLE);
        JsonNode config = parse(variable);
        if (config == null) {
            return Outcome.NOT_CONFIGURED;
        }
        boolean active = config.path("enabled").asBoolean(false) && config.path("agentId").isTextual()
                && !config.path("agentId").asText().isBlank();
        if (!active) {
            return Outcome.NOT_ACTIVE;
        }

        // Absent on a configuration the Manager wrote before revisions existed,
        // which is exactly the operator this check exists to find: read it as 0.
        int provisioned = config.path("provisionedRevision").asInt(0);
        if (provisioned >= shipped.getAsInt()) {
            LOGGER.debugf("[OPERATOR] The Platform Operator is current (revision %d).", provisioned);
            return Outcome.CURRENT;
        }
        LOGGER.warnf("[OPERATOR] The Platform Operator on this deployment was set up by an older Manager (revision %d; this build "
                + "ships revision %d), so its instructions and tools are out of date. Open the Manager at /manage/operator and "
                + "choose Upgrade — it rebuilds the operator with the same model and settings.", provisioned, shipped.getAsInt());
        return Outcome.OUTDATED;
    }

    /**
     * The revision the Manager in this build provisions: {@code baseRevision} from
     * {@value #REVISION_RESOURCE} plus one per note listed in
     * {@value #NOTES_RESOURCE}.
     *
     * @return the revision, or empty when either file is absent or unreadable, or
     *         the JSON has no integer {@code baseRevision}
     */
    OptionalInt shippedRevision() {
        try (InputStream revision = openRevisionResource(); InputStream notes = openNotesResource()) {
            if (revision == null || notes == null) {
                return OptionalInt.empty();
            }
            JsonNode base = objectMapper.readTree(revision).path("baseRevision");
            if (!base.canConvertToInt()) {
                return OptionalInt.empty();
            }
            long noteCount = new String(notes.readAllBytes(), StandardCharsets.UTF_8).lines().filter(line -> !line.isBlank()).count();
            return OptionalInt.of(base.asInt() + (int) noteCount);
        } catch (IOException e) {
            LOGGER.debugf(e, "[OPERATOR] %s or %s could not be read.", REVISION_RESOURCE, NOTES_RESOURCE);
            return OptionalInt.empty();
        }
    }

    /** Overridable so a test can supply the file without a Manager build. */
    InputStream openRevisionResource() {
        return Thread.currentThread().getContextClassLoader().getResourceAsStream(REVISION_RESOURCE);
    }

    /** Overridable so a test can supply the note list without a Maven build. */
    InputStream openNotesResource() {
        return Thread.currentThread().getContextClassLoader().getResourceAsStream(NOTES_RESOURCE);
    }

    /**
     * The operator configuration as a JSON object, or {@code null} when the
     * variable is missing, blank, not JSON, or not an object — all of which mean
     * there is no operator whose revision could be compared.
     */
    private JsonNode parse(GlobalVariable variable) {
        if (variable == null || variable.value() == null || variable.value().isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(variable.value());
            return node != null && node.isObject() ? node : null;
        } catch (IOException e) {
            LOGGER.debugf("[OPERATOR] The %s variable is not valid JSON; skipping the revision check.", OPERATOR_VARIABLE);
            return null;
        }
    }
}
