#!/usr/bin/env bash
# Start a web-serve spine in an ISOLATED environment, then hand over to the script.
#
#   scripts/web-serve-isolated.sh [--port N] [--host H] [--root DIR]
#
# WHY THIS FILE EXISTS
#
# scripts/web-serve.clj documents that GROG_CONFIG_HOME / GROG_SERVER_SOCKET /
# GROG_SERVER_NO_TCP keep it away from the operator's running spine. It never set
# them — the promise lived only in a comment. A test spine then ran with the live
# config home, and one of those took down a session.
#
# The environment cannot be changed from inside a JVM (no public API; the readers
# call System/getenv), so it is set HERE, in the launcher, which is the only place
# it can be set. The script now REFUSES to start without them; this is the way to
# satisfy that check.
#
# WHAT YOU GET: a spine that writes its rendezvous file under $GSG_WEB_HOME, binds
# its own 0600 socket there, skips the TCP listener entirely, and cannot publish
# over, un-publish, or attach to the running one.
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GSG_WEB_HOME="${GSG_WEB_HOME:-$HOME/.grog-web-serve}"

mkdir -p "$GSG_WEB_HOME"

# Never let these point at the live spine, even if they were exported earlier:
# a stale GROG_CONFIG_HOME from a previous experiment is exactly the accident this
# guards against, and it would not look like an error.
export GROG_CONFIG_HOME="$GSG_WEB_HOME"
export GROG_SERVER_SOCKET="$GSG_WEB_HOME/grog.sock"
export GROG_SERVER_NO_TCP=1

echo "[grog-web-isolated] home   $GSG_WEB_HOME"
echo "[grog-web-isolated] socket $GROG_SERVER_SOCKET"
echo "[grog-web-isolated] tcp    off"
echo "[grog-web-isolated] live spine at \${XDG_CONFIG_HOME:-$HOME/.config}/grog is untouched"

cd "$REPO"
# exec so the JVM replaces this shell: Ctrl-C reaches it directly and there is no
# wrapper process left holding memory after it exits.
exec clojure -M scripts/web-serve.clj "$@"