## chore(deps): security patch releases ahead of the Quarkus platform (2026-12-25)

**Repo:** EDDI · **Branch:** `chore/library-security-updates`

The newest Quarkus platform (4.0.2.1) does not carry these patch and minor releases yet, so `pom.xml` sets them itself:

| Library | From | To |
| --- | --- | --- |
| Netty | 4.2.20.Final | 4.2.22.Final |
| Vert.x | 5.2.3 | 5.2.5 |
| MongoDB Java driver | 5.14.0 | 5.16.0 |
| Jackson 3 (`tools.jackson`) | 3.1.9 | 3.1.10 |
| Jackson 2 | 2.23.0 | 2.23.1 |
| Reactor Netty HTTP (Azure OpenAI) | 1.3.9 | 1.3.10 |
| DOMPurify (Manager, Workforce, documentation site) | 3.5.1 | 3.5.2 |

- **One property each.** `netty.patch.version`, `vertx.patch.version`, `mongodb-driver.patch.version` and `jackson3.patch.version` are temporary: remove each one when the Quarkus platform manages the same or a newer version. `jackson2.version` replaces seven copies of the same number.
- **Enforcer floor.** The `ban-vulnerable-jackson3` rule now refuses Jackson 3 below 3.1.10.
- **Docs.** [`security.md`](../security.md#dependency-advisories-assessed-and-not-overridden) no longer lists the MongoDB driver as waiting for the platform; the enforcer row in [`architecture.md`](../architecture.md) names the new floor.

**Behaviour:** no configuration changes, and nothing to do after upgrading. Vert.x 5.2.5 matches route patterns with a new engine; EDDI registers only literal paths itself, so nothing changes for them.

```decision-log
| 2026-12-25 | Override Netty, Vert.x, the MongoDB driver and Jackson 3 ahead of the Quarkus platform | Security releases exist and the newest platform does not carry them | Waiting for the next platform release |
```
