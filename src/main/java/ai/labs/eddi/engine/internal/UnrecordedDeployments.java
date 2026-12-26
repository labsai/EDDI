/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The places in the agent limit of agents that serve on this node although
 * their deployment could not be recorded, because the database did not take the
 * record.
 * <p>
 * Only its place counts such an agent on the other nodes, so it keeps it. This
 * class only looks, once a minute: a place is given back when the agent no
 * longer serves here, or when it is recorded as deployed. It never writes the
 * record itself: somebody may have undeployed the agent on another node
 * meanwhile. Deploying the agent again records it.
 * <p>
 * Held in memory: a restart ends both the serving and the place.
 */
@ApplicationScoped
public class UnrecordedDeployments {

    private static final Logger LOGGER = Logger.getLogger(UnrecordedDeployments.class);

    /**
     * One kept place; compared by identity. Looked at in the org it was made in.
     */
    private static final class Place {
        private final Deployment.Environment environment;
        private final String agentId;
        private final Integer version;
        private final BooleanSupplier needed;
        private final Runnable release;
        private final OrgPropagation.Captured org = OrgPropagation.capture();

        private Place(Deployment.Environment environment, String agentId, Integer version, BooleanSupplier needed, Runnable release) {
            this.environment = environment;
            this.agentId = agentId;
            this.version = version;
            this.needed = needed;
            this.release = release;
        }
    }

    private final Set<Place> places = ConcurrentHashMap.newKeySet();

    /**
     * Keeps one place for this version: one kept by an earlier attempt to deploy it
     * is given back.
     *
     * @param needed
     *            whether the agent still serves here without a record
     * @param release
     *            gives the place back; called once
     */
    synchronized void keep(Deployment.Environment environment, String agentId, Integer version, BooleanSupplier needed, Runnable release) {
        var kept = new Place(environment, agentId, version, needed, release);
        places.add(kept);
        for (Place place : places) {
            if (place != kept && place.environment == environment && place.agentId.equals(agentId) && place.version.equals(version)
                    && places.remove(place)) {
                place.org.run(place.release);
            }
        }
    }

    @Scheduled(every = "1m", delayed = "1m", identity = "unrecorded-deployments", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void lookOnSchedule() {
        OrgJobs.run("job:UnrecordedDeployments.lookOnSchedule", this::look);
    }

    /** Gives back every place that is no longer needed. */
    void look() {
        places.forEach(this::lookAt);
    }

    /** As {@link #look}, for one agent. */
    void lookAt(String agentId) {
        places.stream().filter(place -> place.agentId.equals(agentId)).forEach(this::lookAt);
    }

    private void lookAt(Place place) {
        try {
            place.org.run(() -> {
                // Whoever removes it gives it back, so that happens once.
                if (!place.needed.getAsBoolean() && places.remove(place)) {
                    place.release.run();
                }
            });
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not check whether agent %s still needs its place in the agent limit; it keeps it: %s", sanitize(place.agentId),
                    sanitize(e.getMessage()));
        }
    }
}
