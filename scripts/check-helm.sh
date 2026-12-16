#!/usr/bin/env bash
# Checks the Helm chart without a cluster: lint, render with the CI values, and validate every
# manifest against the Kubernetes API schemas of the oldest and newest versions we support.
# With KIND_CLUSTER set it also asks a real API server (a kind cluster of that name) to admit
# the manifests into a namespace that enforces the "restricted" Pod Security Standard.
set -euo pipefail

cd "$(dirname "$0")/.."
CHART=deploy/helm/polyglot-bank
VALUES="$CHART/ci/ci-values.yaml"
KUBE_VERSIONS="${KUBE_VERSIONS:-1.30.0 1.34.0}"
OUT="${HELM_RENDER_OUT:-$(mktemp -d)}"
mkdir -p "$OUT"

helm lint --strict "$CHART" -f "$VALUES" --kube-version "${KUBE_VERSIONS##* }"

# The chart refuses to render without an image tag, so a release can never ship ":latest".
if helm template pb "$CHART" > /dev/null 2>&1; then
  echo "the chart rendered without global.image.tag; it must refuse" >&2
  exit 1
fi

for version in $KUBE_VERSIONS; do
  rendered="$OUT/polyglot-bank-$version.yaml"
  helm template pb "$CHART" -f "$VALUES" --namespace bank --kube-version "$version" > "$rendered"
  kubeconform -strict -summary -kubernetes-version "$version" "$rendered"
done

if [ -n "${KIND_CLUSTER:-}" ]; then
  context="kind-$KIND_CLUSTER"
  kubectl --context "$context" create namespace bank --dry-run=client -o yaml \
    | kubectl --context "$context" label --local -f - -o yaml \
        pod-security.kubernetes.io/enforce=restricted pod-security.kubernetes.io/warn=restricted \
    | kubectl --context "$context" apply -f -
  warnings="$(mktemp)"
  kubectl --context "$context" apply --dry-run=server -f "$rendered" 2> "$warnings"
  cat "$warnings" >&2
  if grep -qi "violate PodSecurity\|error" "$warnings"; then
    echo "the API server would not admit the chart as it is" >&2
    exit 1
  fi
fi
echo "Helm chart checks passed"
