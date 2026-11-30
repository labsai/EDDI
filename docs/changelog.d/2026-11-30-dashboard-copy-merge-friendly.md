## Kubernetes dashboard copies stop conflicting on every merge (2026-11-30)

**Repo:** EDDI · **Branch:** `fix/dashboard-copy-merge-friendly`

`scripts/sync-monitoring-assets.py` wrote the Kubernetes copies of the Grafana
dashboards (`k8s/overlays/monitoring/dashboards/*.json`) minified onto one line, so
the 171 KB `eddi-full-metrics-dashboard-1.json` was a single line. Two branches that
edited different panels of `docs/monitoring/eddi-full-metrics-dashboard.json` merged
cleanly in the source, which has one JSON token per line, but changed the same line
of the copy, which conflicted every time. In one night 19 merges of `main` into PR
branches each needed a manual regenerate, and every one of those cost a CI run and a
review-bot pass.

- **`serialise`** now writes `json.dumps(indent=0)`: the source's line breaks, without
  its indentation. The sources are `json.dumps(indent=2)` output, so every line of the
  copy maps to one line of the source, and a merge that resolves in the source
  resolves in the copy too, within each part of the split Full Metrics dashboard. The
  one exception: if the merged panel sizes make `split_dashboard` pick a different row
  boundary, the parts git produced differ from the script's output, `--check` (and
  `DeploymentManifestsTest`) fail, and `python scripts/sync-monitoring-assets.py` must
  be run before the copies pass. A scratch-repo proof with the old and the new script
  covers two branches editing panels in the same part (old: conflict, new: clean),
  adding a panel on one side and editing another on the other (old: conflict, new:
  clean), and edits in different parts (clean either way). `--check` passes on every
  merge result.
- **The split does not move.** Its cut is now placed by a separate `compact_size`
  (minified size), so the line format plays no part in where the dashboard splits.
  The chosen boundary is 1.7 KB from balance and the runner-up 21 KB, so an ordinary
  panel edit does not move a row between the two parts; a merge that does is caught by
  `--check` and fixed by regenerating.
- **Annotation budget:** the line breaks cost two escaped bytes each. The parts now
  escape to about 217 KB and 214 KB, against the unchanged 245,000-byte gate in
  `DeploymentManifestsTest#dashboardConfigMapsFitClientSideApply` (before: about
  195 KB). The headroom drops from about 50 KB to about 28 KB.
- **`.gitattributes`** pins `k8s/overlays/monitoring/dashboards/*.json` to `eol=lf`.
  As CRLF each line break escapes to four bytes, about 21 KB more per part, both in
  that test and in the ConfigMap a Windows checkout ships with `kubectl apply -k`.
- Comments in `k8s/overlays/monitoring/kustomization.yaml`, the script's docstring
  and a `DeploymentManifestsTest` Javadoc no longer say "minified". No gate changed:
  `--check` still compares bytes, and the tree and size tests still run.

**Open PRs:** a branch that regenerated the copy in the old format conflicts on it
once when it merges this change. Resolve it mechanically: keep the merged
`docs/monitoring/` source, run `python scripts/sync-monitoring-assets.py`, then
`git add k8s/overlays/monitoring/dashboards/` and commit. The script reads only the
source, so the conflict markers in the copy do not matter.
