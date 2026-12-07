## Fix: the KV lease handoff grace outlives an acquire that times out during it (2026-12-07)

**Repo / branch:** EDDI, `fix/kv-lease-grace-after-timeout`

**What changed:** follow-up to [#1620](https://github.com/labsai/EDDI/pull/1620), from CodeRabbit's review of its last head. #1620 capped a hold-back at the caller's wait, so an acquire whose wait is shorter than the handoff grace times out at its deadline instead of being parked past it. But `KvLeaseManager.acquireKey` took the hold-back out of the `holdbacks` map before scheduling and kept it only on that waiter. Once that waiter timed out, the grace was gone: a later acquire of the same key on the same node competed for it at once, even though the other node it was released to had not claimed it yet.

- The hold-back now belongs to the key, not to one acquire. It stays in `holdbacks` until its grace runs out, and both `acquireKey` and every retry in `attempt` read it from the map (`holdBackNanos`). The per-waiter `holdback` field is gone.
- An entry is removed when the heartbeat sweep (`expireUnconfirmed`) or an acquire finds its grace over (only that entry: a release may have installed a newer one since), or when this node holds the key again (`grant`). The map therefore holds at most one entry per key released to another node within the last grace.
- `announceReleased` installs the hold-back before it wakes this node's own waiters, so a waiter that was already queued here yields too.

**Tests (`KvLeaseManagerTest`, on the injected grace clock):**
- `holdbackOutlivesTimedOutAcquire`: a 50 ms acquire times out during a 10 s grace; the hold-back stays; after half the grace the sweep keeps it and the next acquire still waits; once the grace is over a wake-up lets that acquire proceed and the entry is cleared.
- `sweepRemovesElapsedHoldback`: the sweep removes an elapsed hold-back, and the next acquire is not held back.
- `handoffGraceSurvivesClockWrap` now lets the first hold-back run out (and checks it was swept) before it re-acquires, since a cancelled acquire no longer ends the grace.

**Design decisions:** the grace length and the wait cap are unchanged; only who owns the hold-back changed. `tryAcquireKey` still ignores it, as before #1620.
