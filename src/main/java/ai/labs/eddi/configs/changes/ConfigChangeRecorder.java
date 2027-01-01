/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.gdpr.ErasedSubjects;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.utils.RestUtilities;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;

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
 * <p>
 * <b>Against a concurrent erasure.</b> A write admitted before a GDPR erasure
 * of its actor can store its row after the erasure's {@code configChanges}
 * participant has pseudonymised that actor's rows — even after the erasure has
 * finished, when the request was slow. So once the row is stored the recorder
 * asks {@link ErasedSubjects} (a fresh read) whether the actor was erased at or
 * after the moment the write was <em>admitted</em>
 * ({@link ChangeContext#admittedAt()}: when its outermost REST request reached
 * {@code ConfigChangeRequestFilter}, or its MCP or dynamic-agent tool call
 * began, carried into the cascade and across the loopback), and if so rewrites
 * that one row as the participant would have. A context without an admission
 * time is checked against the row's time.
 * <p>
 * Why that is enough: erasure records the person, with the time it records
 * them, immediately before its participants run. Either this check reads after
 * that record, and then it sees an erasure time at or after the admission of
 * every write admitted at or before the recorded time, or it reads before the
 * record, and then the row, stored before the check, was stored before the
 * participants ran and the participant's pass rewrites it. A write admitted
 * after the erasure's recorded time is the person acting again, new data of a
 * returning user, and this check keeps it; the participant's pass has no time
 * cutoff, though, so such a row stored before the pass reaches it is rewritten
 * all the same. The comparison is exact to the millisecond, with no clock-skew
 * allowance: a writer whose clock runs ahead of the erasing node can keep a row
 * naming the person until the erasure is run again. When the check cannot be
 * read, the row is pseudonymised all the same (fail closed, counted in
 * {@code eddi.config.changes.erasure_check_failures}): it loses who wrote it
 * rather than risk naming an erased person.
 * <p>
 * One row escapes and keeps the actor and the note until the erasure is run
 * again, which rewrites every row of the actor: a row whose rewrite fails
 * (counted in the same meter, logged at error with the row's id).
 * <p>
 * An actor neither backend can match exactly (U+0000, an unpaired surrogate;
 * {@link IConfigChangeStore#isStorableActor}) gets no row, counted as an append
 * failure.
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
    private final Counter erasureCheckFailures;
    private final ErasedSubjects erasedSubjects;
    private final GdprPseudonymizer pseudonymizer;

    @Inject
    public ConfigChangeRecorder(IConfigChangeStore store, ConfigChangeContext context, MeterRegistry meterRegistry,
            ErasedSubjects erasedSubjects, GdprPseudonymizer pseudonymizer) {
        this(store, context, meterRegistry, Clock.systemUTC(), erasedSubjects, pseudonymizer);
    }

    /** Without the erased-subject check, for tests that do not exercise it. */
    ConfigChangeRecorder(IConfigChangeStore store, ConfigChangeContext context, MeterRegistry meterRegistry, Clock clock) {
        this(store, context, meterRegistry, clock, null, null);
    }

    ConfigChangeRecorder(IConfigChangeStore store, ConfigChangeContext context, MeterRegistry meterRegistry, Clock clock,
            ErasedSubjects erasedSubjects, GdprPseudonymizer pseudonymizer) {
        this.store = store;
        this.context = context;
        this.clock = clock;
        this.erasedSubjects = erasedSubjects;
        this.pseudonymizer = pseudonymizer;
        this.unbound = meterRegistry.counter("eddi.config.changes.unbound");
        this.appendFailures = meterRegistry.counter("eddi.config.changes.append_failures");
        this.recorded = meterRegistry.counter("eddi.config.changes.recorded");
        this.erasureCheckFailures = meterRegistry.counter("eddi.config.changes.erasure_check_failures");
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
            if (!IConfigChangeStore.isStorableActor(ctx.actor())) {
                appendFailures.increment();
                LOGGER.warnf("Not recording a %s of %s/%s: its actor contains U+0000 or an unpaired surrogate, which the change log "
                        + "cannot tell apart from another principal", kind, sanitize(resourceType), sanitize(resourceId));
                return;
            }
            Instant at = Instant.now(clock).truncatedTo(ChronoUnit.MILLIS);
            ConfigChange row = new ConfigChange(null, resourceType, resourceId, version, kind, at, ctx.actor(), ctx.origin(),
                    ctx.client(), ctx.via(), ctx.note(), ctx.changesetId(), basedOnVersion, ctx.restoredFrom(), ctx.compatible());
            ConfigChange stored;
            if (version != null && version > 1 && isVersionWrite(kind)) {
                stored = store.appendIfAbsent(versionWriteId(resourceType, resourceId, version), row);
                if (stored == null) {
                    return;
                }
            } else {
                stored = store.append(row);
            }
            recorded.increment();
            scrubIfErased(stored, erasureCheckTime(ctx, at));
        } catch (RuntimeException e) {
            appendFailures.increment();
            LOGGER.warnf(e, "Failed to record a %s of %s/%s in the config change log", kind, sanitize(resourceType), sanitize(resourceId));
        }
    }

    /**
     * Whether {@code kind} says that a resource version was written. Version 1 is
     * left out of the once-only rule: it is recorded by whoever creates the
     * resource, and nothing claims it a second time.
     */
    private static boolean isVersionWrite(ChangeKind kind) {
        return kind == ChangeKind.UPDATE || kind == ChangeKind.IMPORT || kind == ChangeKind.SYNC;
    }

    /**
     * The row id of the write of one resource version. A version is written once
     * but claimed by every layer that moves its descriptor, possibly in different
     * requests (a sync and the loopback write it makes); the store keeps the first
     * claim. The kinds share the id.
     */
    static String versionWriteId(String resourceType, String resourceId, int version) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((resourceType + '\n' + resourceId + '\n' + version).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JVM has SHA-256", e);
        }
    }

    /**
     * The time a row's actor must have been erased at or after for the row to be
     * rewritten: the admission of the write, else (unknown) the row's own time.
     * Never later than the row's time, and never {@code null}, which
     * {@link ErasedSubjects#covers} would read as "any erasure".
     */
    static Instant erasureCheckTime(ChangeContext ctx, Instant rowTime) {
        Instant admitted = ctx.admittedAt();
        if (admitted == null) {
            return rowTime;
        }
        Instant truncated = admitted.truncatedTo(ChronoUnit.MILLIS);
        return truncated.isBefore(rowTime) ? truncated : rowTime;
    }

    /**
     * Rewrites a just-stored row as erasure would have, when its actor was erased
     * at or after {@code since}, the write's admission (see the class comment).
     */
    private void scrubIfErased(ConfigChange stored, Instant since) {
        if (erasedSubjects == null || pseudonymizer == null || stored == null || stored.id() == null) {
            return;
        }
        String actor = stored.actor();
        if (actor == null || ChangeContext.SYSTEM_ACTOR.equals(actor) || ChangeContext.ANONYMOUS_ACTOR.equals(actor)
                || !ErasedSubjects.isPersonalIdentity(actor)) {
            return;
        }
        boolean erased;
        try {
            erased = erasedSubjects.covers(actor, since);
        } catch (RuntimeException e) {
            erasureCheckFailures.increment();
            LOGGER.warnf("Could not check whether the actor of config change %s was erased; pseudonymising the row: %s",
                    sanitize(stored.id()), e.toString());
            erased = true;
        }
        if (!erased) {
            return;
        }
        try {
            store.pseudonymizeRow(stored.id(), actor, pseudonymizer.pseudonymFor(actor));
        } catch (RuntimeException e) {
            // A re-run of the erasure reaches the row: its participant rewrites every row
            // of the actor.
            erasureCheckFailures.increment();
            LOGGER.errorf("GDPR: config change %s may name an erased actor and could not be pseudonymised; re-run the erasure: %s",
                    sanitize(stored.id()), e.toString());
        }
    }
}
