## 🧹 fix(changelog): rotation also moves old register rows, so the nightly job can run again (2026-12-28)

**Repo:** EDDI (`fix/changelog-register-rotation`)

### What changed and why

The nightly collation failed with "The newest entry alone exceeds the target". The newest entry
was about 3 KB; the real cause was the two running registers, which rotation never touched and
which had grown past the whole 200 KB target together with the header.

- `scripts/rotate-changelog.py` now moves the oldest register rows, by date, into
  `docs/changelog/<YYYY-MM>.md`, under headings of the same names. Each register keeps up to an
  eighth of the target (25 KB). Only single-line rows that lead with a real date move.
- The size check uses the text about to be written, including the regenerated Archive table, so
  a second run changes nothing.
- The error now reports the header, register and newest-entry sizes, and writes nothing.
- `scripts/collate-changelog.py` removes one `../` from links in register rows, as it already
  does for entries. No existing row had a relative link.

**Files:** [`rotate-changelog.py`](../../scripts/rotate-changelog.py),
[`collate-changelog.py`](../../scripts/collate-changelog.py),
[`changelog_common.py`](../../scripts/changelog_common.py),
[`ChangelogRotationScriptTest.java`](../../src/test/java/ai/labs/eddi/docs/ChangelogRotationScriptTest.java)

```decision-log
| 2026-12-28 | Old Decision Log and Regression Notes rows are archived by month; each register keeps at most an eighth of the rotation target | The registers alone had outgrown the target, so rotation could not run | Raising the cap (forbidden); a separate register archive file (the archive directory admits only months) |
```
