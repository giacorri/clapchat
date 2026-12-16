#!/bin/sh
# Creates server/tools/.venv with the packages of requirements.txt; the server tests use it by default.
# Uses uv when available (fast), else python3 -m venv and pip.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
if command -v uv >/dev/null 2>&1; then
    uv venv --allow-existing "$here/.venv"
    VIRTUAL_ENV="$here/.venv" uv pip install -r "$here/requirements.txt"
else
    python3 -m venv "$here/.venv"
    "$here/.venv/bin/pip" install --quiet -r "$here/requirements.txt"
fi
"$here/.venv/bin/python" "$here/clapchat_ai.py" check
