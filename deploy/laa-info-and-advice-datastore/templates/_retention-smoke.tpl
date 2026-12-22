{{- define "your-repo-name.retentionSmokeEnabled" -}}
{{- if not (kindIs "bool" .Values.retentionSmoke.enabled) -}}
{{- fail "retentionSmoke.enabled must be boolean" -}}
{{- end -}}
{{- if .Values.retentionSmoke.enabled -}}
{{- if and (ne .Release.Namespace "laa-info-and-advice-datastore-uat") (ne .Release.Namespace "laa-info-and-advice-datastore-staging") -}}
{{- fail "retention smoke is restricted to the UAT and staging namespaces" -}}
{{- end -}}
{{- if ne .Release.Name "laa-info-and-advice-datastore" -}}
{{- fail "retention smoke is restricted to the canonical release" -}}
{{- end -}}
{{- if not (semverCompare ">=1.27-0" .Capabilities.KubeVersion.Version) -}}
{{- fail "retention smoke requires Kubernetes 1.27 or newer for CronJob timeZone" -}}
{{- end -}}
true
{{- end -}}
{{- end -}}
