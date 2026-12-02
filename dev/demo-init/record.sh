#!/usr/bin/env bash
# Record the Neovim :LatheInit demo: install the plugin, set up a project that has no Lathe in its
# build, use it, and show the project unchanged. Run AFTER ./dev/demo/prepare.sh, which this demo
# shares with the main one (the warm petclinic clone, the isolated Neovim config). See README.md here.
#
#   LATHE_VERSION=0.4.0 ./dev/demo/prepare.sh
#   LATHE_VERSION=0.4.0 ./dev/demo-init/record.sh   ->  docs/nvim-init-<hash>.gif
#
# The cut: title-card → init0 setup → init1 use → end-card. init1 runs on the clone init0 sets up,
# so the beats render in that order.
#
# Rendering, captioning and publishing follow dev/demo/record.sh: per-beat VHS clips in docs/videos/
# (gitignored), a caption bar below the terminal, a content-hashed GIF. LATHE_DEMO_RECAPTION=1
# captions and stitches the last render again, after re-timing the .ass files.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
cd "$repo"
mkdir -p docs/videos
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT

beats_dir="dev/demo-init/beats"
card_bg="0x16181d"
caption_bar=110
title_dur="2.8"
end_dur="3.0"
beats=(init0-setup init1-use)
order=(init-title-card "${beats[@]}" init-end-card)
min_clip_s=6

render_card() {
  local name="$1" dur="$2"
  echo "[demo-init] rendering card $name (${dur}s)"
  ffmpeg -y -f lavfi -i "color=c=$card_bg:s=1800x$((1080 + caption_bar)):r=25:d=$dur" \
    -vf "subtitles=$beats_dir/$name.ass" \
    -c:v libx264 -pix_fmt yuv420p -crf 20 "docs/videos/init-$name.mp4" >/dev/null 2>&1
}

caption() {
  ffmpeg -y -i "$1" -vf "pad=iw:ih+$caption_bar:0:0:color=$card_bg,subtitles=$2" -c:a copy "$3" >/dev/null 2>&1
}

render_beat() {
  local base="$1"
  local tape="$beats_dir/$base.tape" ass="$beats_dir/$base.ass"
  local out="docs/videos/$base.mp4" raw="docs/videos/$base.raw.mp4"
  if [ -n "${LATHE_DEMO_RECAPTION:-}" ] && [ -f "$raw" ]; then
    echo "[demo-init] re-captioning $base from its last render"
    caption "$raw" "$ass" "$out"
    return 0
  fi
  local attempt dur
  for attempt in 1 2 3 4; do
    echo "[demo-init] rendering $base (attempt $attempt)"
    rm -f "$out"
    vhs "$tape" >/dev/null 2>&1 || true
    if [ -f "$out" ]; then
      dur="$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$out" 2>/dev/null || echo 0)"
      if awk "BEGIN{exit !(${dur:-0} > $min_clip_s)}"; then
        echo "[demo-init] captioning $base (${dur}s)"
        mv "$out" "$raw"
        caption "$raw" "$ass" "$out"
        return 0
      fi
      echo "[demo-init] $base too short (${dur:-0}s) — VHS likely dropped, retrying"
    fi
  done
  echo "[demo-init] FAILED to render $base after 4 attempts" >&2
  return 1
}

# A fresh isolated config downloads a Tree-sitter parser and blink.cmp's binary the first time it
# opens a file, and says so on screen: open one off camera first, outside any project.
if [ -z "${LATHE_DEMO_RECAPTION:-}" ]; then
  echo "[demo-init] warming the Neovim config"
  (R="$repo"; source "$repo/dev/demo/env.sh"; mkdir -p "$LATHE_DEMO_WORK/spec" && cd "$LATHE_DEMO_WORK/spec" \
    && printf 'class Warm {}\n' > Warm.java && nvim --headless Warm.java "+sleep 20" +qa >/dev/null 2>&1; rm -f Warm.java) || true
fi

render_card title-card "$title_dur"
render_card end-card "$end_dur"
for base in "${beats[@]}"; do
  render_beat "$base"
done

echo "[demo-init] stitching -> docs/nvim-init.mp4"
: > "$work/list.txt"
for c in "${order[@]}"; do printf "file '%s'\n" "$repo/docs/videos/$c.mp4" >> "$work/list.txt"; done
ffmpeg -y -f concat -safe 0 -i "$work/list.txt" \
  -c:v libx264 -pix_fmt yuv420p -crf 20 -r 25 docs/nvim-init.mp4 >/dev/null 2>&1

echo "[demo-init] deriving the published GIF"
ffmpeg -y -i docs/nvim-init.mp4 \
  -vf "fps=8,scale=1200:-1:flags=lanczos,palettegen=max_colors=256:stats_mode=diff" \
  "$work/palette.png" >/dev/null 2>&1
ffmpeg -y -i docs/nvim-init.mp4 -i "$work/palette.png" \
  -lavfi "fps=8,scale=1200:-1:flags=lanczos[x];[x][1:v]paletteuse=dither=none:diff_mode=rectangle" \
  "$work/nvim-init.gif" >/dev/null 2>&1

# Publish under a content-hashed name, delete the previous one, and repoint the links: the README's
# Neovim section (relative) and the lathe.nvim mirror's (absolute raw URL, as it ships no binary).
hash="$(sha1sum "$work/nvim-init.gif" | cut -c1-8)"
gif="docs/nvim-init-$hash.gif"
for old in docs/nvim-init-*.gif; do
  [ -e "$old" ] && [ "$old" != "$gif" ] && rm -f "$old"
done
mv "$work/nvim-init.gif" "$gif"
sed -i -E "s#\(docs/nvim-init(-[0-9a-f]+)?\.gif\)#($gif)#" README.md
sed -i -E "s#(raw\.githubusercontent\.com/ag-libs/lathe/main/)docs/nvim-init(-[0-9a-f]+)?\.gif#\1$gif#" \
  lathe-neovim/mirror/README.md

echo "[demo-init] done: $gif ($(du -h "$gif" | cut -f1)); README + nvim-mirror links updated"
