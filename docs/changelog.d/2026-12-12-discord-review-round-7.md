## Discord: review round 7 (2026-12-12)

**Repo:** EDDI · **Branch:** `feat/discord-d2`

- **Threads.** Discord's active-thread limit (160006) is reported as the limit, with the advice to
  archive a thread or retry later, instead of telling users to grant permissions they have.
- **Delivery.** A first edit of the deferred message that Discord answers with 10008 (the deferral
  is not stored yet) sends the answer with the bot token instead of dropping it. A message retried
  after unarchiving a thread whose response was lost is no longer posted a second time in the parent
  channel.
- **Rate limits.** An older overlapping answer that still reports remaining capacity no longer
  reopens a bucket that another answer exhausted, until that bucket's own reset passes.
- **Delivery order.** After that fallback, later sends of the same reply stay on the bot route, so a
  later edit of the deferral cannot land after the answer and reorder a group discussion.
