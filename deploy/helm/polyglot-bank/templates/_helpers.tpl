{{/* Labels every object carries. */}}
{{- define "pb.labels" -}}
app.kubernetes.io/part-of: polyglot-bank
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
app.kubernetes.io/version: {{ .root.Chart.AppVersion | quote }}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version }}
{{ include "pb.selector" . }}
{{- end }}

{{/* The selector of one component's pods. */}}
{{- define "pb.selector" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/component: {{ .name }}
{{- end }}

{{/* A component's image: registry/name, pinned by digest when given, else by the required tag. */}}
{{- define "pb.image" -}}
{{- $img := .root.Values.global.image -}}
{{- $repo := printf "%s/%s" $img.registry .c.image -}}
{{- $digest := get (default dict $img.digests) .name -}}
{{- if $digest -}}
{{ $repo }}@{{ $digest }}
{{- else -}}
{{ $repo }}:{{ required "global.image.tag is required: an immutable tag such as sha-<commit>, or set global.image.digests" $img.tag }}
{{- end -}}
{{- end }}

{{/* Ports a component listens on, the HTTP port first. */}}
{{- define "pb.ports" -}}
- name: http
  containerPort: {{ .c.port }}
  protocol: TCP
{{- range .c.extraPorts }}
- name: {{ .name }}
  containerPort: {{ .port }}
  protocol: TCP
{{- end }}
{{- end }}

{{/* TLS parameters for a Postgres URL: the mode, and the mounted CA when one is configured. */}}
{{- define "pb.pgTls" -}}
sslmode={{ .Values.global.postgres.sslmode }}
{{- if .Values.global.postgres.caSecret }}&sslrootcert=/etc/polyglot-bank/postgres/ca.crt{{ end }}
{{- end -}}
