#!/usr/bin/env bash
set -eu
cd -- "$(dirname -- "$0")"
case "$(uname -s)" in
    MINGW*|MSYS*) exec python pack.py "$@" ;;
    *) exec python3 pack.py "$@" ;;
esac
