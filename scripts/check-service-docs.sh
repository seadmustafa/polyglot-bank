#!/usr/bin/env bash
# Fails when a deployable has no page in docs/services, or a page lacks a required section.
#
# Every directory under services/ and apps/ is a deployable. Its page is
# docs/services/<name>.md and must carry the sections listed in SECTIONS, so the Phase 6 exit
# gate ("every service documented") stays true as services are added.
#
#   scripts/check-service-docs.sh
set -euo pipefail

cd "$(dirname "$0")/.."

SECTIONS=("Responsibilities" "Interfaces" "Data" "Flows" "Failure behaviour" "Run and test")

failed=0
for dir in services/*/ apps/*/; do
  name=$(basename "$dir")
  page="docs/services/$name.md"
  if [[ ! -f "$page" ]]; then
    echo "missing: $page (for $dir)"
    failed=1
    continue
  fi
  for section in "${SECTIONS[@]}"; do
    if ! grep -qx "## $section" "$page"; then
      echo "$page: missing section '## $section'"
      failed=1
    fi
  done
  if ! grep -q '```mermaid' "$page"; then
    echo "$page: has no diagram"
    failed=1
  fi
  if ! grep -qF "](${name}.md)" docs/services/README.md; then
    echo "docs/services/README.md: does not link $name.md"
    failed=1
  fi
done

if [[ $failed -ne 0 ]]; then
  exit 1
fi
echo "every deployable has a complete page in docs/services"
