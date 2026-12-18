#!/usr/bin/env bash
# Fails when a Mermaid diagram in the docs does not parse.
#
# GitHub renders ```mermaid blocks in the browser and shows a parse error in place of a broken
# one, which no other check would notice. This renders every block with the Mermaid CLI, using
# the Chrome already on the machine (CHROME, default google-chrome).
#
#   scripts/check-mermaid.sh
set -euo pipefail

cd "$(dirname "$0")/.."

MERMAID_CLI_VERSION="11.17.1"
CHROME="${CHROME:-$(command -v google-chrome || command -v chromium || true)}"
if [[ -z "$CHROME" ]]; then
  echo "no Chrome found; set CHROME to a Chrome or Chromium binary" >&2
  exit 2
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

printf '{"executablePath": "%s", "args": ["--no-sandbox", "--disable-gpu"]}\n' "$CHROME" >"$work/puppeteer.json"

# One .mmd file per block, named after its Markdown file and position.
python3 - "$work" <<'PY'
import pathlib
import re
import sys

out = pathlib.Path(sys.argv[1])
files = [pathlib.Path("README.md"), *sorted(pathlib.Path("docs").rglob("*.md"))]
for md in files:
    blocks = re.findall(r"^```mermaid\n(.*?)^```", md.read_text(encoding="utf-8"), re.S | re.M)
    for index, block in enumerate(blocks):
        name = str(md).replace("/", "__").removesuffix(".md")
        (out / f"{name}--{index}.mmd").write_text(block, encoding="utf-8")
PY

shopt -s nullglob
diagrams=("$work"/*.mmd)
failed=0
for diagram in "${diagrams[@]}"; do
  if ! PUPPETEER_SKIP_DOWNLOAD=1 npm exec --yes --package="@mermaid-js/mermaid-cli@${MERMAID_CLI_VERSION}" -- \
    mmdc --quiet --puppeteerConfigFile "$work/puppeteer.json" \
    --input "$diagram" --output "${diagram%.mmd}.svg" >"${diagram%.mmd}.log" 2>&1; then
    name=$(basename "$diagram" .mmd)
    file="${name%--*}"
    echo "does not parse: ${file//__//}.md, diagram $((${name##*--} + 1))"
    grep -m1 -A3 "Error" "${diagram%.mmd}.log" || tail -5 "${diagram%.mmd}.log"
    failed=1
  fi
done

if [[ $failed -ne 0 ]]; then
  exit 1
fi
echo "${#diagrams[@]} Mermaid diagrams parse"
