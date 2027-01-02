## docs(upgrade): the Helm chart now sets a request body limit on ingress-nginx (2027-01-01)

**Repo:** EDDI (`docs/upgrade-notes-6.8-limits`)

### What changed and why

Since chart 3.3.1 the ingress-nginx defaults (`ingress.nginxDefaults`, on unless switched off) set EDDI's own 60 MB body limit on the Ingress. An Ingress
annotation beats the controller's ConfigMap, so an operator who set a limit there loses it on upgrade, in
either direction. The Kubernetes page and the chart's comments said so, the upgrade guide did not. The 6.8 section of the
[upgrade guide](../upgrading-from-6.5.md) now has a row for it, with the setting that keeps the old limit.

### Decision

`eddi.documents.structure.read-deadline-seconds` gets no upgrade note: no released version has the
property, and its current behaviour is in the [configuration reference](../configuration-reference.md).
