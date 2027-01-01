{{/*
EDDI Helm Chart — Template helpers
*/}}

{{/*
Expand the name of the chart.
*/}}
{{- define "eddi.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Create a default fully qualified app name.
*/}}
{{- define "eddi.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{/*
The EDDI image tag: eddi.image.tag when set, otherwise the chart's appVersion.
Chart.yaml is then the one place a release has to move, and the image and the
app.kubernetes.io/version label cannot disagree unless an operator overrides
the tag on purpose.
*/}}
{{- define "eddi.imageTag" -}}
{{- .Values.eddi.image.tag | default .Chart.AppVersion -}}
{{- end }}

{{/*
Common labels.

helm.sh/chart carries the chart NAME AND VERSION. It used to render just the
name, which made the label the constant string "eddi" on every release of every
chart version — so `kubectl get all -l helm.sh/chart=eddi-1.0.1`, the standard
way to ask a live cluster which chart revision produced an object, matched
nothing.
*/}}
{{- define "eddi.labels" -}}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/part-of: eddi
{{ include "eddi.selectorLabels" . }}
{{- end }}

{{/*
Selector labels
*/}}
{{- define "eddi.selectorLabels" -}}
app.kubernetes.io/name: {{ include "eddi.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{/*
The messaging coordinator.

Coalesced to the values.yaml default and lowercased ONCE, so the guard in
configmap.yaml, the EDDI_MESSAGING_TYPE it renders and the line NOTES.txt prints
cannot disagree about what a value means. They did: the guard read
`default "in-memory" .Values.eddi.messagingType` while both renders read the raw
value, so a values file carrying a bare `messagingType:` — a YAML null — passed
the guard as "in-memory" and then rendered `EDDI_MESSAGING_TYPE:` with nothing
after it (Sprig's `quote` skips a nil) under an install note reading
"Messaging: ".

`default` runs BEFORE toString, as everywhere else in this chart: `toString nil`
is fmt.Sprintf("%v", nil), the literal, non-empty, TRUTHY string "<nil>".
*/}}
{{- define "eddi.messagingType" -}}
{{- lower (toString (default "in-memory" .Values.eddi.messagingType)) }}
{{- end }}

{{/*
Service account name
*/}}
{{- define "eddi.serviceAccountName" -}}
{{- if .Values.serviceAccount.create }}
{{- default (include "eddi.fullname" .) .Values.serviceAccount.name }}
{{- else }}
{{- default "default" .Values.serviceAccount.name }}
{{- end }}
{{- end }}

{{/*
Deployment update strategy type: eddi.updateStrategy, or by messaging type when
it is empty or null — Recreate for in-memory (one JVM against the database at a
time), RollingUpdate for nats (replicas coordinate through NATS). The value is
either a plain string ("Recreate" / "RollingUpdate") or the Deployment's own
strategy object ({type: ..., rollingUpdate: {...}}), so a values file written
for either shape renders.
*/}}
{{- define "eddi.updateStrategy" -}}
{{- $value := .Values.eddi.updateStrategy }}
{{- $configured := "" }}
{{- if kindIs "map" $value }}{{ $configured = toString (default "" $value.type) }}{{ else }}{{ $configured = toString (default "" $value) }}{{ end }}
{{- if $configured }}{{ $configured }}{{ else if eq (include "eddi.messagingType" .) "nats" }}RollingUpdate{{ else }}Recreate{{ end }}
{{- end }}

{{/*
Termination grace: eddi.terminationGracePeriodSeconds, else 80 s in cluster
mode (drain 65 s + preStop, readiness grace, open responses and a margin for the
final audit flush) and 35 s otherwise.
*/}}
{{- define "eddi.terminationGracePeriodSeconds" -}}
{{- $configured := toString (default "" .Values.eddi.terminationGracePeriodSeconds) }}
{{- if $configured }}{{ $configured }}{{ else if eq (include "eddi.messagingType" .) "nats" }}80{{ else }}35{{ end }}
{{- end }}

{{/*
Shutdown drain timeout: eddi.shutdownDrainTimeoutSeconds, else 65 s in cluster
mode; empty (the application default) otherwise.
*/}}
{{- define "eddi.shutdownDrainTimeoutSeconds" -}}
{{- $configured := toString (default "" .Values.eddi.shutdownDrainTimeoutSeconds) }}
{{- if $configured }}{{ $configured }}{{ else if eq (include "eddi.messagingType" .) "nats" }}65{{ end }}
{{- end }}

{{/*
NATS servers for EDDI: the in-chart StatefulSet's pods (all of them, so the
client fails over without DNS) or nats.externalUrl. tls:// when the in-chart
NATS runs TLS, so the scheme says what the connection is; EDDI verifies the
certificate's host names against these pod names
(<fullname>-nats-<i>.<fullname>-nats — a SAN of *.<fullname>-nats covers them).
*/}}
{{- define "eddi.natsUrl" -}}
{{- if .Values.nats.enabled -}}
{{- $fullname := include "eddi.fullname" . -}}
{{- $scheme := ternary "tls" "nats" (and .Values.nats.tls.enabled true) -}}
{{- $urls := list -}}
{{- range $i := until (int .Values.nats.replicas) -}}
{{- $urls = append $urls (printf "%s://%s-nats-%d.%s-nats:4222" $scheme $fullname $i $fullname) -}}
{{- end -}}
{{- join "," $urls -}}
{{- else -}}
{{- .Values.nats.externalUrl -}}
{{- end -}}
{{- end }}

{{/*
The NATS account of the in-chart NATS under nats.isolation (default EDDI).
*/}}
{{- define "eddi.natsAccount" -}}
{{- $account := (.Values.nats.isolation | default dict).account | default "EDDI" | toString -}}
{{- if not (regexMatch "^[A-Za-z0-9_-]+$" $account) -}}
{{- fail (printf "nats.isolation.account %q may only contain letters, digits, '_' and '-'" $account) -}}
{{- end -}}
{{- $account -}}
{{- end }}

{{/*
EDDI's reply-subject prefix (EDDI_NATS_INBOX_PREFIX): _INBOX_<account> under
nats.isolation, so the user's subscribe permission can name it; jnats' default
_INBOX otherwise, which every existing permission set allows.
*/}}
{{- define "eddi.natsInboxPrefix" -}}
{{- if and .Values.nats.enabled (.Values.nats.isolation | default dict).enabled -}}
_INBOX_{{ include "eddi.natsAccount" . }}
{{- else -}}
_INBOX
{{- end -}}
{{- end }}

{{/*
The CA EDDI trusts for NATS, as a Secret name with key ca.crt: the in-chart NATS'
TLS Secret, or nats.externalCaSecretName for an external NATS. Empty: the JVM's
default CAs.
*/}}
{{- define "eddi.natsCaSecret" -}}
{{- if and .Values.nats.enabled .Values.nats.tls.enabled -}}
{{- .Values.nats.tls.secretName -}}
{{- else if and (not .Values.nats.enabled) .Values.nats.externalUrl -}}
{{- .Values.nats.externalCaSecretName -}}
{{- end -}}
{{- end }}

{{/*
The password of EDDI's own MongoDB user (mongodb.appUsername). mongodb.appPassword
when set; otherwise derived from mongodb.rootPassword with sha256 — stable across
renders (no lookup, so `helm template` and GitOps agree), distinct from the root
password, and not reversible to it, so EDDI's connection string no longer hands out
the root credential. Hex, so it needs no URI encoding.
*/}}
{{- define "eddi.mongodbAppPassword" -}}
{{- if .Values.mongodb.appPassword -}}
{{- .Values.mongodb.appPassword -}}
{{- else -}}
{{- printf "eddi-app:%s" (required "mongodb.rootPassword is required when mongodb.enabled=true" .Values.mongodb.rootPassword) | sha256sum -}}
{{- end -}}
{{- end }}

{{- /*
  A value written into a Java properties file (application-secrets.properties,
  postgres-secrets.properties), read by Properties.load and then by SmallRye
  Config's expression expansion. Two layers, escaped for in reverse order:
    - SmallRye Config 4 (Quarkus 4: EDDI images after 6.7.1) expands a value
      only when it holds "${". It parses such a value: "${...}" is an
      expression and a backslash escapes the next character ("\$" is a "$",
      "\\" a "\", "\n" a line break). A value without "${" is taken as it
      is, backslashes and "$$" included. So only a value holding "${" is
      escaped for it, with each backslash doubled and each "$" written "\$".
    - Properties.load: a backslash starts an escape and a line break ends the
      entry, so each backslash is doubled and CR/LF are written \r / \n; a
      leading blank is dropped, so it is written "\ ".
  U+0085, U+2028 and U+2029 are line breaks to YAML, and a blank at the end of
  the line gets lost in the render: these are written as \uXXXX too.
  Images up to and including 6.7.1 (SmallRye Config 3, the chart's default
  appVersion among them) expand every value and collapse "$$" and "\$" to "$",
  so on them a value holding "$$" or "\$" without "${", or a backslash
  together with "${", still reaches EDDI changed; no single spelling reads back
  the same under both versions. DeploymentManifestsTest runs this helper's two
  replace chains through Properties.load and the SmallRye Config EDDI ships with
  and compares the result.
*/}}
{{- define "eddi.propertyValue" -}}
{{- $s := . | toString -}}
{{- if contains "${" $s }}{{ $s = $s | replace "\\" "\\\\" | replace "$" "\\$" }}{{ end -}}
{{- $v := $s | replace "\\" "\\\\" | replace "\n" "\\n" | replace "\r" "\\r" | replace "\u0085" "\\u0085" | replace "\u2028" "\\u2028" | replace "\u2029" "\\u2029" -}}
{{- if hasSuffix " " $v }}{{ $v = printf "%s\\u0020" (trimSuffix " " $v) }}{{ else if hasSuffix "\t" $v }}{{ $v = printf "%s\\u0009" (trimSuffix "\t" $v) }}{{ end -}}
{{- if or (hasPrefix " " $v) (hasPrefix "\t" $v) }}{{ "\\" }}{{ end -}}
{{- $v -}}
{{- end }}

{{/*
A scalar as the string an annotation has to be: a number out of a values file is a
float to Helm, which would print 104857600 as 1.048576e+08. Null is empty.
*/}}
{{- define "eddi.annotationValue" -}}
{{- if kindIs "invalid" . }}{{ else if and (kindIs "float64" .) (eq (float64 (int64 .)) .) }}{{ int64 . }}{{ else }}{{ toString . }}{{ end }}
{{- end }}

{{- /*
  A size in bytes as plain digits, or nothing when it is unset or 0. Call it with
  (dict "name" <value path> "value" <value>). A number from a values file is a
  float64, which would print as 5.36870912e+08, or with some Helm versions a
  json.Number: of kind string, but not the string regexMatch takes. And a string that is no whole
  number ("512M") must fail here, because int64 turns it into 0, which means off. It
  does the same to a leading zero and to a number too large for it, and cuts a
  fraction off, so those fail too.
*/}}
{{- define "eddi.wholeBytes" -}}
{{- $v := .value -}}
{{- if kindIs "string" $v -}}
{{- $v = $v | toString -}}
{{- if not (regexMatch "^(0|[1-9][0-9]*)?$" $v) }}{{ fail (printf "%s must be a whole number of bytes (for example 536870912), not %q." .name $v) }}{{ end -}}
{{- else if not (or (kindIs "invalid" $v) (kindIs "float64" $v) (kindIs "int64" $v) (kindIs "int" $v)) -}}
{{- fail (printf "%s must be a whole number of bytes (for example 536870912), not %v." .name $v) }}
{{- end -}}
{{- $bytes := int64 ($v | default 0) -}}
{{- if or (and (kindIs "string" $v) $v (ne $v (printf "%d" $bytes))) (and (kindIs "float64" $v) (ne $v (float64 $bytes))) -}}
{{- fail (printf "%s must be a whole number of bytes (for example 536870912), not %v." .name $v) }}
{{- end -}}
{{- if lt $bytes 0 }}{{ fail (printf "%s must not be negative." .name) }}{{ end -}}
{{- if gt $bytes 0 }}{{ $bytes }}{{ end -}}
{{- end }}

{{- /*
  The largest PDF an upload may be, or nothing with large uploads off. A size that
  leaves no room for the 1 MiB added below would overflow into a negative limit.
*/}}
{{- define "eddi.largeUploadBytes" -}}
{{- $large := include "eddi.wholeBytes" (dict "name" "eddi.attachments.large.maxSizeBytes" "value" (dig "attachments" "large" "maxSizeBytes" "" .Values.eddi)) -}}
{{- if gt (int64 ($large | default "0")) 9223372036853727231 }}{{ fail "eddi.attachments.large.maxSizeBytes is too large." }}{{ end -}}
{{- $large -}}
{{- end }}

{{- /*
  The HTTP body limit large uploads need: the large limit plus 1 MiB of multipart
  framing. Nothing when large uploads are off or EDDI's own limit
  (quarkus.http.limits.max-body-size, 60M) is enough.
*/}}
{{- define "eddi.largeUploadBodyBytes" -}}
{{- $large := int64 (include "eddi.largeUploadBytes" . | default "0") -}}
{{- if gt (add $large 1048576) 62914560 }}{{ add $large 1048576 }}{{ end -}}
{{- end }}
