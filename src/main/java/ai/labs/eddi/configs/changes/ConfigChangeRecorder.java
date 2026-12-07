/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.utils.RestUtilities;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Appends one row to the configuration change log for each descriptor write.
 * <p>
 * Called by {@code DocumentDescriptorStore} after a write succeeded, never
 * before: a refused write leaves no row, and the admin-action ledger keeps the
 * attempt. A failure to append is logged and counted
 * ({@code eddi.config.changes.append_failures}) and never fails the request,
 * because the resource is already written.
 * <p>
 * A write with no {@link ChangeContext} bound or attached is recorded as
 * {@link ChangeOrigin#SYSTEM} by {@code system} and counted in
 * {@code eddi.config.changes.unbound}: a non-zero count means a writer path
 * that binds no context.
 */
@ApplicationScoped
public class ConfigChangeRecorder {

    private static final Logger LOGGER = Logger.getLogger(ConfigChangeRecorder.class);

    private static final String CONVERSATION_AUTHORITY = "ai.labs.conversation";

    private final IConfigChangeStore store;
    private final ConfigChangeContext context;
    private final Clock clock;
    private final Counter unbound;
    private final Counter appendFailures;
    private final Counter recorded;

    @Inject
    public ConfigChangeRecorder(IConfigChangeStore store, ConfigChangeContext context, MeterRegistry meterRegistry) {
        this(store, context, meterRegistry, Clock.systemUTC());
    }

    ConfigChangeRecorder(IConfigChangeStore store, ConfigChangeContext context, MeterRegistry meterRegistry, Clock clock) {
        this.store = store;
        this.context = context;
        this.clock = clock;
        this.unbound = meterRegistry.counter("eddi.config.changes.unbound");
        this.appendFailures = meterRegistry.counter("eddi.config.changes.append_failures");
        this.recorded = meterRegistry.counter("eddi.config.changes.recorded");
    }

    /**
     * Records a change to the resource a descriptor describes.
     *
     * @param kind
     *            what happened; {@link ChangeKind#NONE} records nothing
     * @param resource
     *            the descriptor's {@code resource} URI, with the version the write
     *            produced or touched
     * @param basedOnVersion
     *            for an update, the version it started from; otherwise {@code null}
     */
    public void record(ChangeKind kind, URI resource, Integer basedOnVersion) {
        if (kind == null || kind == ChangeKind.NONE || resource == null) {
            return;
        }
        try {
            if (CONVERSATION_AUTHORITY.equals(resource.getHost())) {
                return;
            }
            IResourceStore.IResourceId id = RestUtilities.extractResourceId(resource);
            if (id == null || id.getId() == null) {
                LOGGER.debugf("Not recording a %s of %s: no resource id in it", kind, sanitize(String.valueOf(resource)));
                return;
            }
            record(kind, resource.getHost(), id.getId(), id.getVersion(), basedOnVersion);
        } catch (RuntimeException e) {
            appendFailures.increment();
            LOGGER.warnf(e, "Failed to record a %s of %s in the config change log", kind, sanitize(String.valueOf(resource)));
        }
    }

    /**
     * Records a change by id, for writers that have no descriptor URI at hand: a
     * permanent delete reads it first, a writer that bypasses descriptors passes
     * the type itself.
     */
    public void record(ChangeKind kind, String resourceType, String resourceId, Integer resourceVersion, Integer basedOnVersion) {
        if (kind == null || kind == ChangeKind.NONE || resourceId == null || CONVERSATION_AUTHORITY.equals(resourceType)) {
            return;
        }
        try {
            ChangeContext ctx = context.current();
            if (ctx == null) {
                unbound.increment();
                LOGGER.debugf("A %s of %s/%s ran with no change context bound; recorded as system", kind, sanitize(resourceType),
                        sanitize(resourceId));
                ctx = ChangeContext.system(null, null);
            }
            // A store that writes its own descriptor on create (connections) says
            // CREATE whoever calls it; called by an import or a sync, the resource came
            // from the archive or the source instance.
            if (kind == ChangeKind.CREATE && (ctx.origin() == ChangeOrigin.IMPORT || ctx.origin() == ChangeOrigin.SYNC)) {
                kind = ChangeKind.IMPORT;
            }
            // Import and sync share their writers (the import's create path, the
            // upgrade executor), which say IMPORT. The origin, taken from the endpoint,
            // says which one it was.
            if (kind == ChangeKind.IMPORT && ctx.origin() == ChangeOrigin.SYNC) {
                kind = ChangeKind.SYNC;
            }
            // One delete of a resource is one row, even where two layers flag its
            // descriptor in the same request (RestVersionInfo and DocumentDescriptorFilter,
            // at descriptor versions that can differ). The kinds share the key: after a
            // permanent delete the filter can read an older descriptor still saying
            // deleted=false and report a plain DELETE, and the first, permanent, row is
            // the one that is true.
            if ((kind == ChangeKind.DELETE || kind == ChangeKind.DELETE_PERMANENT) && !context.firstInRequest("delete:" + resourceId)) {
                return;
            }
            // Versions start at 1; 0 is what a URI without one parses to.
            Integer version = resourceVersion != null && resourceVersion > 0 ? resourceVersion : null;
            Instant at = Instant.now(clock).truncatedTo(ChronoUnit.MILLIS);
            store.append(new ConfigChange(null, resourceType, resourceId, version, kind, at, ctx.actor(), ctx.origin(), ctx.client(),
                    ctx.via(), ctx.note(), ctx.changesetId(), basedOnVersion, ctx.restoredFrom(), ctx.compatible()));
            recorded.increment();
        } catch (RuntimeException e) {
            appendFailures.increment();
            LOGGER.warnf(e, "Failed to record a %s of %s/%s in the config change log", kind, sanitize(resourceType), sanitize(resourceId));
        }
    }
}
