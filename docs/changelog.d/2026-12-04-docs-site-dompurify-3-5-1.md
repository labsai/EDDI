## Docs site: DOMPurify 3.5.1 for GHSA-hrxw-jjj6-2g2j (2026-12-04)

**Repo / branch:** EDDI, `fix/docs-site-dompurify-3.5.1`

**What changed:** `Trivy Filesystem Scan` failed on every PR, because `docs-site/package-lock.json` still locked DOMPurify 3.4.17. That version is affected by the same high-severity advisory, [GHSA-hrxw-jjj6-2g2j](https://github.com/advisories/GHSA-hrxw-jjj6-2g2j), that #1586 fixed for the UIs. This change moves the docs site's DOMPurify to 3.5.1. It is Dependabot's change from #1585, carried over unchanged: only the version, tarball URL and integrity hash in the lockfile change. It is carried over because CodeRabbit does not review pull requests opened by Dependabot.

**Design decisions:** the version is bumped, not added to the Trivy ignore list, for the same reason as #1586: the advisory concerns the sanitizer itself.
