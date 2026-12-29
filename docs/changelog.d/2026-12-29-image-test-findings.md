## Role-related findings from testing a release image (2026-12-29)

Repo `labsai/EDDI`, branch `fix/image-test-findings`. Found with Keycloak roles on.

- **"My memory" answered 403 to an editor.** Workforce offers the page to everyone, but the user-memory REST endpoints (`/usermemorystore/memories` and `/usermemorystore/self`) admitted only `eddi-admin` and `eddi-user`. They now admit `eddi-editor` too. Every method is owner-checked (the Slack copy stays admin-only), so an editor, like a user, reaches only their own memories; administrators keep access to everyone's. The Manager's User data page keeps `eddi-admin`/`eddi-user`, because its Properties tab reads a store that still does.
- **Request access offered "Can chat" for workflows and building blocks.** Only an agent's panel offers it now; the others default to "Can view".
- **Updates was shown to `eddi-approver`, whose update check is refused.** A new `updates.read` capability hides the page from an account that holds none of the roles that may read it.
- **A team the caller may not open showed an empty board.** The Workforce board now says so and links back. This covers the group store's 403 (editors). An end user reads the catalog, where a missing team may only be unlisted, so their board is unchanged.
- **Log injection (CodeQL 689, 690).** `SecretResolver` sanitizes vault references where it logs them.
