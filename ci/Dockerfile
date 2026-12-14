# syntax=docker/dockerfile:1
#
# ci/Dockerfile — everything the grog CI needs to run the offline test gate AND
# to build the full release (both jars + renderer + Windows NSIS installer +
# Linux AppImage) from a Linux container.
#
#   docker build -f ci/Dockerfile -t grog-ci:2 .
#   docker save grog-ci:2 | gzip | ssh <runner> 'gunzip | docker load'
#
# THERE IS NO REGISTRY. The image is built and moved by hand: `docker save` |
# `ssh` | `docker load` onto the runner, with no `docker push` anywhere. So
# .gitlab-ci.yml names it directly (`image: grog-ci:2`) and NOTHING here is
# reproducible from git alone — if the runner loses the image, the job falls
# back to a cold pull and starts downloading, and it must be rebuilt with the
# two commands above.
#
# BUILD IT ANYWHERE, BUT RUN IT WHERE THE KERNEL CAN EXEC 32-BIT. The smoke
# check at the bottom no longer execs wine, so a build on a kernel that
# refuses a 32-bit ELF (7.3.x) is fine. Only the RUN needs such a kernel,
# and that is the runner (6.1.x).
#
# Base: Ubuntu 24.04 ("noble") — deliberately the same OS the GitHub workflow
# uses (ubuntu-24.04). That matters: the AppImage packaging step needs libfuse2,
# and on 24.04 that package is named libfuse2t64 (on 22.04 it is libfuse2).
#
# This file IS the answer to "what do I install in a container": each block
# below corresponds to a toolchain the build actually invokes, with the reason.
FROM eclipse-temurin:21-jdk-noble

ENV DEBIAN_FRONTEND=noninteractive \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8

# --- 1. base fetch/unpack tools + headless X -------------------------------
#   git          : `scripts/eca-jar.sh` shallow-clones the ECA fork, and the
#                  Clojure CLI fetches git deps (test runner, tools.build).
#   curl/wget    : the toolchain installers below.
#   unzip/zip/tar: `bb dist --bundle` writes .zip + .tar.gz.
#   xvfb/xauth   : a $DISPLAY for the Wine steps (see 2).
#   jq           : handy in CI, small.
#   rlwrap       : the `clj` wrapper wants it (we mostly call `clojure`).
RUN apt-get update && apt-get install -y --no-install-recommends \
      ca-certificates curl wget gnupg git openssh-client \
      unzip zip tar xz-utils jq rlwrap \
      xvfb xauth \
 && rm -rf /var/lib/apt/lists/*

# --- 2. Wine (32-bit capable) + FUSE ---------------------------------------
# Wine is NOT for signing. electron-builder builds NSIS in two passes: makensis
# emits an intermediate installer, then it RUNS that installer to capture the
# uninstaller it writes at runtime — on Linux that step is execWine(...). rcedit
# (the grog icon + version stamping) also runs under Wine.
#
# The NSIS installer is 32-BIT, so a 64-bit-only Wine dies with:
#   wine: failed to load C:\windows\syswow64\ntdll.dll (c0000135)
# Adding the i386 architecture + wine32 gives Wine a working 32-bit subsystem.
# (`wine32` resolves to wine32:i386 once i386 is enabled.)
#
# libfuse2 is required by electron-builder's AppImage step; on noble it ships as
# libfuse2t64, so try that first and fall back for older bases.
RUN dpkg --add-architecture i386 \
 && apt-get update \
 && apt-get install -y wine wine32 wine64 \
 && (apt-get install -y libfuse2t64 || apt-get install -y libfuse2) \
 && rm -rf /var/lib/apt/lists/*

# --- 3. Node 24 ------------------------------------------------------------
# The renderer is ClojureScript (shadow-cljs) + Tailwind, and the packaging step
# needs electron + electron-builder. Node 24 matches the GitHub workflow.
# NOTE: do NOT bake NODE_ENV=production — npm skips devDependencies (electron,
# shadow-cljs, tailwind, electron-builder) when it is set.
RUN curl -fsSL https://deb.nodesource.com/setup_24.x -o /tmp/nodesource_setup.sh \
 && bash /tmp/nodesource_setup.sh \
 && apt-get install -y --no-install-recommends nodejs \
 && rm -rf /var/lib/apt/lists/* /tmp/nodesource_setup.sh \
 && node --version && npm --version

# --- 4. Clojure CLI --------------------------------------------------------
RUN curl -fsSL -o /tmp/linux-install.sh \
      https://github.com/clojure/brew-install/releases/latest/download/linux-install.sh \
 && chmod +x /tmp/linux-install.sh \
 && /tmp/linux-install.sh \
 && rm /tmp/linux-install.sh \
 && clojure --version

# --- 5. babashka ------------------------------------------------------------
# `bb` is the entry point for the build (bb dist -> scripts/build_dist.clj) and
# for several tests.
RUN curl -fsSL -o /tmp/bb-install \
      https://raw.githubusercontent.com/babashka/babashka/master/install \
 && chmod +x /tmp/bb-install \
 && /tmp/bb-install --dir /usr/local/bin \
 && rm /tmp/bb-install \
 && bb --version

# Git may refuse to read a checkout owned by another uid (GitLab clones as the
# runner user); allow it so `scripts/eca-jar.sh` and friends can work.
RUN git config --system --add safe.directory '*'

# --- PRE-BAKE THE DEPENDENCY CACHES ----------------------------------------
# Maven + gitlibs + npm (incl. the Electron binary) are baked INTO the image,
# so a CI job starts with every dependency present and downloads nothing. This
# is the whole point of the hand-moved image: the pipeline installs the
# TOOLCHAIN per job (see .gitlab-ci.yml), but the DEPS live here.
#
# WHERE THINGS LAND (and why /warm is NOT the trick):
#   - Maven   -> ~/.m2/repository  (clojure -P writes here; persists)
#   - gitlibs -> ~/.gitlibs        (git-sourced deps; persists)
#   - npm     -> /opt/web/node_modules + ~/.npm/_cacache
#   - electron-> /opt/web/node_modules/electron (the real binary, ~100MB)
#   - e-builder -> ~/.cache/electron-builder (winCodeSign + nsis, unpacked)
# The warm checkout is REMOVED after warming, so node_modules must be built in
# a directory that SURVIVES the rm. /opt/web is that directory for the renderer.
#
# EVERY ALIAS, NOT JUST THE DEFAULT. `clojure -P` with no alias resolves ONLY
# the project's top-level :deps. Anything an alias adds is invisible to it, so
# that jar is still fetched at job time — and a `-P` that leaves a hole is
# worse than none, because the offline job then fails on the ONE alias nobody
# prepped. Measured 2026-12-14 on grog-ci:1 (built 2026-12-13, before this
# fix), with the container's network OFF:
#     root        -M / -e / ...   offline OK
#     grog_mcp    -M:test         offline OK
#     grog_mcp    -T:build        NEEDED NET  (tools.build 0.10.8, and
#                                  org.clojure/clojure 1.12.8 via its pom)
#     clients/web -M (shadow-cljs) NEEDED NET  (reagent 1.2.0, re-frame 1.4.3)
# The web one is the renderer's whole classpath: clients/web/deps.edn declares
# reagent/re-frame/shadow-cljs as TOP-LEVEL :deps, so it is `clojure -P` in that
# directory — and the job never did that at all.
#
# `-T` MUST NOT BE MIXED WITH `-M` IN ONE PREP. `clojure -P -M:mcp -M:test
# -T:build` resolves the `-M` aliases and SKIPS the tool alias: the `:deps` of
# `:build` are never fetched and the jar is still missing at job time
# (measured 2026-12-14 — `-P -T:build` alone bakes tools.build 0.10.8, while
# the combined form leaves it absent, silently, and exits 0). Every `-T:` alias
# therefore gets its own `-P` invocation below.
#
# ELECTRON is deliberately downloaded (no ELECTRON_SKIP_BINARY_DOWNLOAD): the
# packaging step needs the real binary, and baking it here is exactly what
# saves the per-job ~100MB download. npm 11 gates install scripts behind
# `npm install-scripts approve`, so electron's postinstall is approved
# explicitly — without it the binary is silently absent (measured 2026-12-13).
COPY . /warm
RUN set -e; \
    cd /warm; \
    clojure -P; \
    clojure -P -T:build; \
    clojure -P -M:eca-test -M:web -M:jline-native; \
    (cd grog_mcp && clojure -P -T:build); \
    (cd grog_mcp && clojure -P -M:mcp -M:http -M:test); \
    (cd clients/web && clojure -P); \
    for d in grog-*/ ; do \
      if [ -f "$d/deps.edn" ]; then \
        (cd "$d" && { clojure -P -T:build 2>/dev/null || true; }; \
                    { clojure -P -M:test 2>/dev/null || true; }; \
                    clojure -P 2>/dev/null || true); \
      fi; \
    done; \
    mkdir -p /opt/web; \
    cp -a clients/web/package.json clients/web/package-lock.json /opt/web/; \
    cd /opt/web; \
    npm install-scripts approve electron electron-winstaller 2>/dev/null || true; \
    ELECTRON_SKIP_BINARY_DOWNLOAD= npm ci; \
    npm cache verify >/dev/null 2>&1 || true; \
    cd /; rm -rf /warm

# --- PRE-BAKE electron-builder's own downloads ----------------------------
# `bb dist` packages the Windows NSIS installer, and electron-builder fetches
# and unpacks `winCodeSign` (and the AppImage runtime) on FIRST USE — outside
# npm, so `npm ci` above does not cover it. That is the download at DIST time,
# and why a warm image can still hit the network there.
#
# Run the REAL packaging step against a throwaway project instead of
# hand-fetching the archives: electron-builder's cache keys are its own
# business, and a hand-unpacked directory with the wrong layout is silently
# re-downloaded. A minimal project packs in seconds and leaves the cache warm
# for the real build. It is allowed to FAIL — a fetch hiccup here must not
# break the image, and the dist job then downloads what is missing, exactly
# as it does today.
#
# The versions are READ from clients/web/package.json — from /opt/web, which
# survives the `rm -rf /warm` in the RUN above — so this cannot drift from
# the renderer's own runtime.
#
# APPROVE COMES AFTER INSTALL. `npm install-scripts approve` resolves the
# packages that are ALREADY installed, so running it first fails with
# "ENOMATCH: No installed packages match" and the approval never lands
# (measured 2026-12-14: the whole seed quietly did nothing and the cache
# stayed empty). Install, approve, then pack.
#
# --dir PACKS WITHOUT THE INSTALLER, which is deliberate: it fetches and
# unpacks electron's runtime and the electron-builder binaries (winCodeSign,
# the AppImage runtime) — the downloads this is here to warm — without
# needing Wine, so the seed works on a host whose kernel cannot exec 32-bit.
RUN set -e; \
    ELEC=$(node -p "require('/opt/web/package.json').devDependencies.electron"); \
    EB=$(node -p "require('/opt/web/package.json').devDependencies['electron-builder']"); \
    mkdir -p /warm-eb && cd /warm-eb; \
    printf '{"name":"seed","version":"0.0.0","main":"main.js","devDependencies":{"electron":"%s","electron-builder":"%s"}}\n' \
      "$ELEC" "$EB" > package.json; \
    printf 'console.log("seed")\n' > main.js; \
    ( npm install --no-audit --no-fund >/dev/null 2>&1 \
      && npm install-scripts approve electron electron-builder electron-winstaller >/dev/null 2>&1 || true; \
      npx electron-builder --linux AppImage --publish never --dir >/dev/null 2>&1 \
      && npx electron-builder --win nsis --publish never --dir >/dev/null 2>&1 ) \
      || echo "WARN: electron-builder seed incomplete; dist will fetch what is missing"; \
    du -sh /root/.cache/electron-builder 2>/dev/null || true; \
    cd /; rm -rf /warm-eb

# Smoke-check that every tool is on PATH at image build time, so a broken image
# fails here rather than 10 minutes into a pipeline.
#
# WINE IS CHECKED, NOT EXECUTED. `wine --version` execs the 32-bit
# /usr/lib/wine/wine, and some kernels refuse to exec a 32-bit ELF at all
# ("cannot execute: required file not found", even though the loader resolves
# every library). The machine this was developed on does (7.3.x), while the
# runner does not (6.1.x) and runs the NSIS step. Asserting execution here
# would fail the build on a machine that is only ever the BUILDER, for a
# reason that does not affect the runner: measured 2026-12-14, the image
# could not be rebuilt at all for that reason alone. The presence check is
# what this smoke test is actually for: a missing wine is the failure worth
# catching.
RUN set -e; \
    java -version; \
    node --version; npm --version; \
    clojure --version; \
    bb --version; \
    git --version; \
    test -x /usr/lib/wine/wine || { echo "FATAL: wine32 is missing (no /usr/lib/wine/wine)" >&2; exit 1; }; \
    echo "wine32 present (not executed: a 32-bit exec depends on the host kernel)"; \
    xvfb-run --help >/dev/null && echo "xvfb-run ok"
