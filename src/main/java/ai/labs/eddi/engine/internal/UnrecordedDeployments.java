/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Agents that serve on this node although their deployment could not be
 * recorded, because the database did not take the record.
 * <p>
 * Such an agent is not taken out of service. Until it is recorded, only its
 * place in the agent limit counts it on the other nodes, so it keeps that
 * place, and the record is tried again once a minute, at most
 * {@value #MAX_ATTEMPTS} times. After that the place is still kept while the
 * agent serves, and the log says what to do. The place is given back when the
 * record is written or the agent no longer serves here; an agent that was
 * undeployed meanwhile is not recorded as deployed.
 * <p>
 * Held in memory: a restart ends both the serving and the place.
 */
@ApplicationScoped
public class UnrecordedDeployments {

    private static final Logger LOGGER = Logger.getLogger(UnrecordedDeployments.class);

    /** Attempts to write one record, a minute apart. */
    static final int MAX_ATTEMPTS = 60;

    /**
     * @param isServing
     *            whether the agent still serves on this node
     * @param record
     *            writes the record; throws when it could not
     * @param onRecorded
     *            what a recorded deployment does next
     * @param release
     *            gives the agent's place in the agent limit back
     */
    record Deployment(BooleanSupplier isServing, Runnable record, Runnable onRecorded, Runnable release) {
    }

    /** Its monitor is held while the record is written and during an undeploy. */
    private static final class Entry {
        private final Deployment deployment;
        /** Bound to the organisation of the deployment. */
        private final Runnable retry;
        private int attempts;

        private Entry(Deployment deployment, Runnable retry) {
            this.deployment = deployment;
            this.retry = retry;
        }
    }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    static String key(Environment environment, String agentId, Integer version) {
        return environment + "/" + agentId + "/" + version;
    }

    /**
     * @return false when the record of this deployment is being tried again
     *         already; {@code deployment} is then not used
     */
    boolean add(String key, Deployment deployment, RuntimeException cause) {
        var entry = new Entry(deployment, OrgPropagation.wrap(() -> retry(key)));
        if (entries.putIfAbsent(key, entry) != null) {
            return false;
        }
        LOGGER.warnf("Agent %s serves on this node, but its deployment could not be recorded; trying again every minute. Until then it keeps "
                + "its place in the agent limit, and is not deployed on other nodes or after a restart: %s", sanitize(key),
                sanitize(cause.getMessage()));
        return true;
    }

    /** The deployment is recorded. */
    void settled(String key) {
        Entry entry = entries.get(key);
        if (entry != null) {
            synchronized (entry) {
                settle(key, entry);
            }
        }
    }

    /**
     * Runs an undeploy so that no record written here lands in the middle of it. If
     * it fails, the agent may still serve and stays listed.
     */
    <T> T undeploy(String key, Callable<T> undeploy) throws Exception {
        Entry entry = entries.get(key);
        if (entry == null) {
            return undeploy.call();
        }
        synchronized (entry) {
            T result = undeploy.call();
            settle(key, entry);
            return result;
        }
    }

    @Scheduled(every = "1m", delayed = "1m", identity = "unrecorded-deployments", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void retryOnSchedule() {
        OrgJobs.run("job:UnrecordedDeployments.retryOnSchedule", this::retryAll);
    }

    void retryAll() {
        entries.forEach((key, entry) -> {
            try {
                entry.retry.run();
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not try again to record the deployment of agent %s: %s", sanitize(key), sanitize(e.getMessage()));
            }
        });
    }

    private void retry(String key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return;
        }
        synchronized (entry) {
            if (entries.get(key) != entry) {
                return;
            }
            if (!entry.deployment.isServing().getAsBoolean()) {
                settle(key, entry);
                return;
            }
            if (entry.attempts >= MAX_ATTEMPTS) {
                return;
            }
            entry.attempts++;
            try {
                entry.deployment.record().run();
            } catch (RuntimeException e) {
                if (entry.attempts == MAX_ATTEMPTS) {
                    LOGGER.errorf("The deployment of agent %s could not be recorded in %d attempts, and is not tried again. The agent serves on "
                            + "this node and keeps its place in the agent limit. Check the database, then deploy the agent again: %s",
                            sanitize(key), MAX_ATTEMPTS, sanitize(e.getMessage()));
                } else {
                    LOGGER.debugf("The deployment of agent %s still cannot be recorded: %s", sanitize(key), sanitize(e.getMessage()));
                }
                return;
            }
            settle(key, entry);
            LOGGER.infof("The deployment of agent %s is recorded now", sanitize(key));
            entry.deployment.onRecorded().run();
        }
    }

    private void settle(String key, Entry entry) {
        if (entries.remove(key, entry)) {
            entry.deployment.release().run();
        }
    }
}
