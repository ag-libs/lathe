#!/usr/bin/env bash
# Prepare everything the demo tapes need, on a Linux laptop. Idempotent.
#
#   1. build + install Lathe from this checkout, unless LATHE_VERSION names another version;
#   2. clone spring-petclinic at a pinned commit into $LATHE_DEMO_WORK (~/lathe-demo, outside this
#      repo), and commit a .mvn/extensions.xml registering Lathe at LATHE_VERSION, as a project that
#      uses Lathe would: every clone of it, beat 0's among them, has the registration;
#   3. take an ISOLATED COPY of the tracked sample config examples/nvim (dev/demo/.nvim), so the
#      demo is reproducible from the repo and never leaks anything from your personal ~/.config.
#      Override with LATHE_DEMO_NVIM_CONFIG to record with a different config;
#   4. run the first build once on that clone. It warms what the on-camera build (beat 0, on a fresh
#      clone of it) would otherwise wait for — Maven's wrapper, petclinic's dependencies, Lathe's
#      jars, the server install — and leaves the clone set up for beats 1-6.
#
# Then: ./dev/demo/record.sh
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
src_cfg="${LATHE_DEMO_NVIM_CONFIG:-$repo/examples/nvim}"
R="$repo"
# shellcheck source=env.sh
source "$here/env.sh"

# Only the snapshot comes from this checkout: any other version is the one extensions.xml registers,
# so the first build resolves it (from ~/.m2, or Central for a release) and building here would not.
if [ "$LATHE_VERSION" = "0.1.0-SNAPSHOT" ]; then
  echo "[demo] building + installing Lathe…"
  (cd "$repo" && mvn -q install -DskipTests)
else
  echo "[demo] using Lathe $LATHE_VERSION, which the first build resolves"
fi

echo "[demo] cloning spring-petclinic at $PETCLINIC_COMMIT…"
if [ ! -d "$PETCLINIC/.git" ]; then
  mkdir -p "$(dirname "$PETCLINIC")"
  git clone -q "$PETCLINIC_URL" "$PETCLINIC"
fi
git -C "$PETCLINIC" fetch -q origin
git -C "$PETCLINIC" checkout -q -B main "$PETCLINIC_COMMIT"
git -C "$PETCLINIC" reset -q --hard
git -C "$PETCLINIC" clean -q -fdx
mkdir -p "$PETCLINIC/.mvn"
cat >"$PETCLINIC/.mvn/extensions.xml" <<XML
<extensions>
  <extension>
    <groupId>io.github.ag-libs</groupId>
    <artifactId>lathe-maven-extension</artifactId>
    <version>$LATHE_VERSION</version>
  </extension>
</extensions>
XML
git -C "$PETCLINIC" add .mvn/extensions.xml
git -C "$PETCLINIC" -c user.name=demo -c user.email=demo@example.com commit -q -m "Register Lathe"

echo "[demo] copying the sample Neovim config from $src_cfg …"
[ -d "$src_cfg" ] || { echo "[demo] no config at $src_cfg (set LATHE_DEMO_NVIM_CONFIG)" >&2; exit 1; }
rm -rf "$here/.nvim" "$LATHE_CACHE"
mkdir -p "$here/.nvim/config/nvim" "$here/.nvim/state/nvim"
cp -r "$src_cfg/." "$here/.nvim/config/nvim/"

echo "[demo] warming plugins into the isolated copy…"
nvim --headless "+Lazy! sync" +qa || true

echo "[demo] running petclinic's first build…"
(cd "$PETCLINIC" && ./mvnw -q -B clean test -Dlathe.capture.only=true)
[ -x "$PETCLINIC/.lathe/lathe-launcher.sh" ] \
  || { echo "[demo] no launcher at $PETCLINIC/.lathe — did the first build set it up?" >&2; exit 1; }

echo
echo "[demo] ready. Record with: ./dev/demo/record.sh"
