{{/*
Expand the name of the chart.
*/}}
{{- define "dynamq.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Create a default fully qualified app name.
*/}}
{{- define "dynamq.fullname" -}}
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
Create chart name and version as used by the chart label.
*/}}
{{- define "dynamq.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Common labels
*/}}
{{- define "dynamq.labels" -}}
helm.sh/chart: {{ include "dynamq.chart" . }}
{{ include "dynamq.selectorLabels" . }}
{{- if .Chart.AppVersion }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
{{- end }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{/*
Broker selector labels
*/}}
{{- define "dynamq.selectorLabels" -}}
app.kubernetes.io/name: {{ include "dynamq.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/component: broker
{{- end }}

{{/*
Admin UI common labels
*/}}
{{- define "dynamq.adminUi.labels" -}}
helm.sh/chart: {{ include "dynamq.chart" . }}
{{ include "dynamq.adminUi.selectorLabels" . }}
{{- if .Chart.AppVersion }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
{{- end }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{/*
Admin UI selector labels
*/}}
{{- define "dynamq.adminUi.selectorLabels" -}}
app.kubernetes.io/name: {{ include "dynamq.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/component: admin-ui
{{- end }}

{{/*
ServiceAccount name
*/}}
{{- define "dynamq.serviceAccountName" -}}
{{- if .Values.serviceAccount.create }}
{{- default (include "dynamq.fullname" .) .Values.serviceAccount.name }}
{{- else }}
{{- default "default" .Values.serviceAccount.name }}
{{- end }}
{{- end }}

{{/*
Headless service name for Hazelcast Kubernetes discovery
*/}}
{{- define "dynamq.headlessServiceName" -}}
{{- printf "%s-headless" (include "dynamq.fullname" .) | trunc 63 | trimSuffix "-" }}
{{- end }}
