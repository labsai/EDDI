## New agent signing keys are ML-DSA-65 by default (2026-12-23)

**Repo:** labsai/EDDI · **Branch:** `feat/pqc-ml-dsa-default`

Step PQ-5g of [the post-quantum plan](../../planning/pqc-readiness-plan.md).

- **Backend:** `POST /agentstore/agents/{id}/signing-keys` without `algorithm` creates an ML-DSA-65 key; it was Ed25519. The default is one constant, `SignatureAlgorithm.DEFAULT_FOR_NEW_KEYS`. Ed25519 and ML-DSA-87 can still be asked for by name.
- **Manager:** ML-DSA-65 is preselected next to **Generate signing key**. The chosen algorithm is now always sent. It used to be left out for Ed25519, which would have turned that choice into an ML-DSA key.
- **Unchanged:** existing keys, what they signed, and the rule that a key stored without an algorithm is Ed25519. Nothing is rotated.
- **Upgrade note:** finish the rolling upgrade before changing any key. The docs said an older node refuses to save an agent with an ML-DSA key; that was only true of unreleased builds. A 6.7 node accepts the agent, sends its messages unsigned, and drops a key's `revoked` flag when it rewrites the agent. Corrected in [Upgrading from 6.5](../upgrading-from-6.5.md#new-agent-signing-keys-are-ml-dsa-65-generate-them-only-after-every-node-runs-68) and [Agent Signing Keys](../agent-signing.md#algorithms).
- **Platform Operator:** no change. It has no tool to generate a key, its prompt names no default, and it reads [Agent Signing Keys](../agent-signing.md) on demand.

```decision-log
| 2026-12-23 | New agent signing keys default to ML-DSA-65, ahead of the plan's triggers | Generating a key is an explicit admin action, so nobody is moved without asking, and an admin who names no algorithm should not get the weaker one. ML-DSA-65 over 87: about 30 % smaller signatures; CNSA 2.0 users choose 87 per key |
```
