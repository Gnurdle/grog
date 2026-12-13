# syntax=docker/dockerfile:1
#
# ci/Dockerfile — everything the grog CI needs to run the offline test gate AND
# to build the full release (both jars + renderer + Windows NSIS installer +
# Linux AppImage) from a Linux container.
#
#   docker build -f ci/Dockerfile -t grog-ci:1 .
#   docker save grog-ci:1 -o grog-ci-image.tar   # hand the tar to the runner
#
# THERE IS NO REGISTRY. The image is built and moved by hand (docker load on
# the runner, no docker push anywhere), so .gitlab-ci.yml does NOT reference
# it: the pipeline installs the toolchain per job (ubuntu:24.04 + apt), and
# THIS Docker file is the reference recipe the install mirrors — same tools,
# same versions, same reasons. Keep the two in step or they drift silently.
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

# --- OPTIONAL: pre-warm the dependency caches into the image ---------------
# Uncomment to bake Maven + gitlibs + npm (incl. the Electron binary) into the
# image. It makes the first CI job much faster and removes a lot of per-job
# network, at the cost of a big image and a rebuild whenever a deps.edn or
# package-lock.json changes (COPY invalidates the layer).
#
#   COPY . /warm
#   RUN cd /warm \
#    && clojure -P \
#    && (cd grog_mcp && clojure -P -M:mcp -M:test -T:build) \
#    && (cd clients/web && npm ci)
#
# A .dockerignore excluding .git, node_modules, target/, dist/, .cpcache and
# .shadow-cljs keeps that COPY from pulling in megabytes of local build output.

# Smoke-check that every tool is on PATH at image build time, so a broken image
# fails here rather than 10 minutes into a pipeline.
RUN set -e; \
    java -version; \
    node --version; npm --version; \
    clojure --version; \
    bb --version; \
    git --version; \
    wine --version; \
    xvfb-run --help >/dev/null && echo "xvfb-run ok"
