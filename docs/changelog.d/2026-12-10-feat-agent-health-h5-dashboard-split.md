## Full Metrics Reference ships as three Kubernetes dashboards (2026-12-10)

Repo and branch: EDDI, `feat/agent-health-h5`.

The H5 panels pushed part 2 of the two-part Full Metrics Reference past the client-side `kubectl apply` annotation budget (`DeploymentManifestsTest.dashboardConfigMapsFitClientSideApply`). `scripts/sync-monitoring-assets.py` now splits the dashboard into three parts (`PARTS = 3`) at the row boundaries that minimise the largest part; part 1 keeps the uid `eddi-metrics-all`, parts 2 and 3 get `-2` and `-3`, and each links to the others. The kustomization generates a third ConfigMap, the Grafana Deployment projects it, and the test, `docs/kubernetes.md` and the monitoring guide name three parts. The Helm chart is untouched. No panels were removed.
