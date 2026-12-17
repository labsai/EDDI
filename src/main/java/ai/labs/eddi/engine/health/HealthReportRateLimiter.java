/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Rate limits of the public owner report endpoint, per node: token buckets that
 * refill continuously. They are arranged so that requests with tokens that lead
 * nowhere can never use up the capacity of a link already being read (the
 * shared lookup bucket is the one limit they share with a link's first read on
 * this node, see below).
 * <ul>
 * <li><b>Lookups of unknown tokens</b> are charged <em>before</em> the database
 * lookup, to two buckets: {@value #CLIENT_LOOKUPS_PER_MINUTE} a minute per
 * client address and {@value #LOOKUPS_PER_MINUTE} a minute across all clients.
 * A token that turns out to belong to a live link gets both back
 * ({@link #found}), and a token hash found within the last
 * {@value #KNOWN_MINUTES} minutes is not charged to them, so these buckets
 * bound the database lookups that unknown tokens cost. The shared one is per
 * node, not per client: while it is used up, the <em>first</em> read on this
 * node of a link not found here recently is refused too; a link already being
 * read is not.</li>
 * <li><b>Hashes found missing</b> are remembered for {@value #MISSED_MINUTES}
 * minutes (at most {@value #MISSED_HASHES}), and answered as not found without
 * a lookup and without charging anything ({@link #recentlyMissed}): an unknown
 * token sent again is not charged again.</li>
 * <li><b>Per link</b>: {@value #PER_LINK_PER_MINUTE} reads a minute — an owner
 * reloading a page is far below it; a script hammering one link is not. For a
 * known hash it is charged <em>before</em> the database lookup (the lookup is
 * still made, so a revoked link stops at once), so a held token cannot buy
 * unlimited lookups; otherwise once the link is found.</li>
 * <li><b>All found reports</b>: {@value #GLOBAL_PER_MINUTE} a minute, charged
 * with the per-link bucket, so the endpoint cannot load the health stores — and
 * unknown tokens never count against it.</li>
 * </ul>
 * The client address is the remote address as Quarkus resolves it: the peer, or
 * — only with {@code quarkus.http.proxy.proxy-address-forwarding} and a peer in
 * {@code quarkus.http.proxy.trusted-proxies} — the forwarded client. A raw
 * {@code X-Forwarded-For} is never read: it is the caller's to forge. Behind a
 * proxy that is not configured that way every client shares the proxy's
 * address, which is why the per-client bucket only ever charges unknown tokens.
 */
@ApplicationScoped
public class HealthReportRateLimiter {

    static final int PER_LINK_PER_MINUTE = 30;
    static final int GLOBAL_PER_MINUTE = 300;
    static final int LOOKUPS_PER_MINUTE = 60;
    static final int CLIENT_LOOKUPS_PER_MINUTE = 10;
    static final int KNOWN_MINUTES = 10;
    static final int MISSED_MINUTES = 10;
    static final int MISSED_HASHES = 50_000;
    private static final double MINUTE_NANOS = 60_000_000_000.0;

    /** A token bucket refilled at {@code limit} per minute. */
    static final class Bucket {
        private final int limit;
        private double tokens;
        private long last;

        Bucket(int limit, long now) {
            this.limit = limit;
            this.tokens = limit;
            this.last = now;
        }

        synchronized boolean tryAcquire(long now) {
            long elapsed = now - last;
            if (elapsed > 0) {
                tokens = Math.min(limit, tokens + (double) elapsed * limit / MINUTE_NANOS);
                last = now;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }

        synchronized void refund() {
            tokens = Math.min(limit, tokens + 1.0);
        }
    }

    /**
     * What a lookup was charged to, so a found link can be refunded.
     *
     * @param charged
     *            charged to the lookup buckets (an unknown hash)
     * @param read
     *            already charged to the read buckets (a known hash): the caller
     *            must not call {@link #tryRead} again for this request
     */
    public record Charge(boolean allowed, String client, boolean charged, boolean read) {
    }

    private final LongSupplier nanos;
    private final Bucket global;
    private final Bucket lookups;
    private final Cache<String, Bucket> links;
    private final Cache<String, Bucket> clients;
    private final Cache<String, Boolean> known;
    /** Hashes a lookup found nothing for: the negative cache. */
    private final Cache<String, Boolean> unknown;

    public HealthReportRateLimiter() {
        this(System::nanoTime);
    }

    HealthReportRateLimiter(LongSupplier nanos) {
        this.nanos = nanos;
        long now = nanos.getAsLong();
        this.global = new Bucket(GLOBAL_PER_MINUTE, now);
        this.lookups = new Bucket(LOOKUPS_PER_MINUTE, now);
        this.links = Caffeine.newBuilder().maximumSize(10_000).expireAfterAccess(Duration.ofMinutes(2)).build();
        this.clients = Caffeine.newBuilder().maximumSize(50_000).expireAfterAccess(Duration.ofMinutes(2)).build();
        this.known = Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofMinutes(KNOWN_MINUTES)).build();
        this.unknown = Caffeine.newBuilder().maximumSize(MISSED_HASHES).expireAfterWrite(Duration.ofMinutes(MISSED_MINUTES)).build();
    }

    /**
     * Charges one database lookup of {@code tokenHash} for {@code client} — before
     * the lookup. A hash recently found is charged to its read buckets
     * ({@link #tryRead}) instead, and refused when they are empty; any other takes
     * one from the client's bucket and one from the shared lookup bucket, and is
     * refused when either is empty.
     */
    public Charge tryLookup(String tokenHash, String client) {
        if (known.getIfPresent(tokenHash) != null) {
            return new Charge(tryRead(tokenHash), client, false, true);
        }
        long now = nanos.getAsLong();
        String key = client == null || client.isBlank() ? "unknown" : client;
        Bucket perClient = clients.get(key, k -> new Bucket(CLIENT_LOOKUPS_PER_MINUTE, now));
        if (!perClient.tryAcquire(now)) {
            return new Charge(false, key, false, false);
        }
        if (!lookups.tryAcquire(now)) {
            perClient.refund();
            return new Charge(false, key, false, false);
        }
        return new Charge(true, key, true, false);
    }

    /**
     * The lookup found a live link: what it was charged is given back, and the hash
     * is known for {@value #KNOWN_MINUTES} minutes.
     */
    public void found(String tokenHash, Charge charge) {
        known.put(tokenHash, Boolean.TRUE);
        unknown.invalidate(tokenHash);
        if (charge != null && charge.charged()) {
            lookups.refund();
            Bucket perClient = clients.getIfPresent(charge.client());
            if (perClient != null) {
                perClient.refund();
            }
        }
    }

    /**
     * The lookup found nothing (unknown, expired, revoked): no longer known, and
     * answered {@code 404} from memory for {@value #MISSED_MINUTES} minutes
     * ({@link #recentlyMissed}) — a link's token never comes back to life, so the
     * same junk sent again costs neither a lookup nor the shared bucket.
     */
    public void missed(String tokenHash) {
        known.invalidate(tokenHash);
        unknown.put(tokenHash, Boolean.TRUE);
    }

    /**
     * Whether a lookup of this token hash found nothing within the last
     * {@value #MISSED_MINUTES} minutes on this node: the caller answers it as not
     * found without a lookup and without charging any bucket.
     */
    public boolean recentlyMissed(String tokenHash) {
        return unknown.getIfPresent(tokenHash) != null;
    }

    /**
     * Whether the found link with this token hash may be read once more — its own
     * bucket, then the shared one for found reports.
     */
    public boolean tryRead(String tokenHash) {
        long now = nanos.getAsLong();
        Bucket link = links.get(tokenHash, k -> new Bucket(PER_LINK_PER_MINUTE, now));
        if (!link.tryAcquire(now)) {
            return false;
        }
        if (!global.tryAcquire(now)) {
            link.refund();
            return false;
        }
        return true;
    }
}
