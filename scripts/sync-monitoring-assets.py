#!/usr/bin/env python3
"""Copy the monitoring assets in docs/monitoring/ to where Kubernetes needs them.

docs/monitoring/ holds the one editable copy of the alert rules and the Grafana
dashboards. Two delivery paths cannot read it:

  - Helm only reads files inside the chart, so the PrometheusRule template reads
    helm/eddi/files/eddi-alerts.yml (and, in cluster mode,
    helm/eddi/files/eddi-cluster-alerts.yml).
  - kustomize refuses files outside the kustomization root, so the monitoring
    component's configMapGenerator reads k8s/overlays/monitoring/eddi-alerts.yml
    and k8s/overlays/monitoring/dashboards/*.json.

This script writes those copies. The alert rules are copied byte for byte. The
dashboards are re-serialised without indentation: a ConfigMap applied with
client-side `kubectl apply` must fit the 256 KiB last-applied-configuration
annotation. The Full Metrics Reference does not fit in one, so its
Kubernetes copy is SPLIT into three dashboards (see `split_dashboard`), each in a
ConfigMap of its own. docs/monitoring/ keeps the single dashboard; Compose and a
manual import use that.

The copies keep the source's line breaks: one JSON token per line, exactly as in
docs/monitoring/, only without the leading spaces (see `serialise`). They used to
be minified onto a single line, so two branches editing different panels of the
source, which git merges line by line without trouble, conflicted on the copy
every time. The line-for-line guarantee holds within each part of the split
dashboard: if a merge changes the panel sizes enough for `split_dashboard` to pick
another row boundary, the merged parts differ from this script's output and
`--check` fails until the copies are regenerated.

Usage (from the repository root):

  python scripts/sync-monitoring-assets.py           write the copies
  python scripts/sync-monitoring-assets.py --check   exit 1 if any copy is stale

DeploymentManifestsTest runs the same comparison, so a stale copy fails the build.
"""

import json
import sys
from itertools import accumulate, combinations
from pathlib import Path

SOURCE = Path("docs/monitoring")
ALERTS = "eddi-alerts.yml"
# Cluster-mode rules: Helm only. The chart's PrometheusRule appends their groups in
# cluster mode; the kustomize monitoring component serves single-node EDDI.
CLUSTER_ALERTS = "eddi-cluster-alerts.yml"
DASHBOARDS = ("eddi-operations-dashboard.json", "eddi-grafana-dashboard.json")
# Copied to Kubernetes in SPLIT_PARTS parts; see split_dashboard.
SPLIT_DASHBOARD = "eddi-full-metrics-dashboard.json"
SPLIT_PARTS = 3

K8S = Path("k8s/overlays/monitoring")
HELM_FILES = Path("helm/eddi/files")


def serialise(data: dict) -> bytes:
    """The copy as written: the source's line structure, without indentation.

    docs/monitoring/ is json.dumps(indent=2) output, so indent=0 breaks a line
    exactly where the source does. A git merge of two edits to different panels
    then resolves in the copy whenever it resolves in the source, within one part
    of a split dashboard; a merge that moves the split needs a regenerate, which
    `--check` enforces. Indentation is
    left out because it would cost about a third of the last-applied annotation
    budget; a line break costs two escaped bytes.
    """
    return (json.dumps(data, indent=0, separators=(",", ":"), ensure_ascii=False) + "\n").encode("utf-8")


def compact_size(data: dict) -> int:
    """Minified size, used only to place the split, so the cut ignores line format."""
    return len(json.dumps(data, separators=(",", ":"), ensure_ascii=False).encode("utf-8"))


def copied(path: Path) -> bytes:
    return serialise(json.loads(path.read_text(encoding="utf-8")))


def part_name(index: int) -> str:
    return SPLIT_DASHBOARD.replace(".json", f"-{index}.json")


def split_dashboard(data: dict) -> list:
    """Split a dashboard into SPLIT_PARTS parts at the row boundaries that keep
    the largest part smallest.

    Only a top-level row starts a part, so a row and the panels it holds stay
    together. Part 1 keeps the source uid, so links and bookmarks to the
    dashboard still land; part k gets `<uid>-k`. Each part links to the others,
    in order. Everything else is copied unchanged, so concatenating the parts'
    panels gives back the source's panels exactly — DeploymentManifestsTest
    checks that.
    """
    panels = data["panels"]
    rows = [i for i, p in enumerate(panels) if p.get("type") == "row" and i > 0]
    sizes = [compact_size({"p": p}) for p in panels]
    starts = [0] + list(accumulate(sizes))

    def largest(bounds: tuple) -> int:
        edges = (0,) + bounds + (len(panels),)
        return max(starts[b] - starts[a] for a, b in zip(edges, edges[1:]))

    # Ties go to the earliest boundaries, so the choice is deterministic.
    cuts = min(combinations(rows, SPLIT_PARTS - 1), key=largest)
    edges = (0,) + cuts + (len(panels),)
    chunks = [panels[a:b] for a, b in zip(edges, edges[1:])]
    uid, title = data["uid"], data["title"]
    uids = [uid] + [f"{uid}-{index}" for index in range(2, SPLIT_PARTS + 1)]
    parts = []
    for index, chunk in enumerate(chunks, start=1):
        part = dict(data)
        part["panels"] = chunk
        part["uid"] = uids[index - 1]
        part["title"] = f"{title} ({index}/{SPLIT_PARTS})"
        part["links"] = list(data.get("links") or []) + [{
            "title": f"{title} ({other}/{SPLIT_PARTS})",
            "type": "link",
            "url": f"/d/{uids[other - 1]}",
            "icon": "dashboard",
            "keepTime": True,
            "includeVars": True,
        } for other in range(1, SPLIT_PARTS + 1) if other != index]
        parts.append(part)
    return parts


def targets() -> dict:
    alerts = (SOURCE / ALERTS).read_bytes()
    wanted = {
        HELM_FILES / ALERTS: alerts,
        K8S / ALERTS: alerts,
        HELM_FILES / CLUSTER_ALERTS: (SOURCE / CLUSTER_ALERTS).read_bytes(),
    }
    for name in DASHBOARDS:
        wanted[K8S / "dashboards" / name] = copied(SOURCE / name)
    source = json.loads((SOURCE / SPLIT_DASHBOARD).read_text(encoding="utf-8"))
    for index, part in enumerate(split_dashboard(source), start=1):
        wanted[K8S / "dashboards" / part_name(index)] = serialise(part)
    return wanted


def lf(content: bytes) -> bytes:
    return content.replace(b"\r\n", b"\n")


def main(argv: list) -> int:
    if not (SOURCE / ALERTS).is_file():
        print("Run from the repository root.", file=sys.stderr)
        return 2
    check = "--check" in argv
    stale = []
    for path, content in targets().items():
        current = path.read_bytes() if path.is_file() else None
        # Line endings are not content: a Windows checkout with core.autocrlf has
        # CRLF in both the source and the copies.
        if current is not None and lf(current) == lf(content):
            continue
        if check:
            stale.append(str(path))
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)
            print(f"wrote {path}")
    if stale:
        print("Stale monitoring copies (run python scripts/sync-monitoring-assets.py):\n  " + "\n  ".join(stale),
              file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
