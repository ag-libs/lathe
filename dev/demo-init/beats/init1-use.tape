# :LatheInit demo, beat 1: use the project beat 0 set up, then show it is unchanged.
# Captions (burned in post-render), see init1-use.ass:
#   (1) "Completion — from the build's classpath"
#   (2) "Go to the test, run it from Neovim"
#   (3) "git status — the project is unchanged"
# Run from the repo root after init0-setup.tape: it uses the clone beat 0 set up with :LatheInit.
#   vhs dev/demo-init/beats/init1-use.tape
#
# Story: completion in Owner.java, grT to OwnerTests, :LatheSyncCaptureTest records how the tests
# start, <leader>tf runs them from that launch. Quit without saving, and `git status` shows a clean tree: `.lathe/` ignores
# itself, and the build files were never touched.
Output "docs/videos/init1-use.mp4"
Require nvim

Set Shell "bash"
Set FontFamily "Monaco, Cascadia Mono NF"
Set FontSize 24
Set Width 1800
Set Height 1080
Set Padding 30
Set TypingSpeed 45ms

# --- hidden setup: beat 0's clone, sources reset; open Owner and wait for the workspace, so
# completion is ready the instant the clip starts. The guards stop on a clone beat 0 did not set up. ---
Hide
Type 'R="$PWD"' Enter
Type 'source "$R/dev/demo/env.sh"' Enter
Type 'renice -n 15 $$ >/dev/null' Enter
Type 'cd "$PETCLINIC_FRESH" || exit 1' Enter
Type 'test -x .lathe/lathe-launcher.sh && test ! -e .mvn/extensions.xml || exit 1' Enter
Type 'git checkout -q -- src' Enter
Type 'clear' Enter
Type 'nvim -n "$PETCLINIC_MAIN" +149' Enter
Wait+Screen@60s /workspace ready/
Type ':lua Snacks.notifier.hide()' Enter
Type ':echo ""' Enter
Sleep 500ms
Show

# blink.cmp maps <Esc> to "cancel the menu": after an insert that may show completion, press Escape
# twice. After `NG`, re-anchor with `_`: the cursor keeps its column.

# --- retype the initializer with completion: getName() comes from NamedEntity ---
Type '149G'
Type '_'
Type 'f='
Type 'w'                  # -> `pet`
Type 'D'                  # drop `pet.getName();`
Type 'a'
Type 'pet.getNa'
Wait+Screen@10s /getName\(\)/
Sleep 1800ms              # read the menu
Enter                     # accept -> pet.getName()
Escape
Sleep 150ms
Escape
Type 'A'
Type ';'
Escape
Sleep 2000ms              # the line compiles clean

# --- go to the test class, record how its tests start (:LatheInit runs none), then run them ---
Type 'grT'
Wait+Screen@15s /class OwnerTests/
Sleep 1800ms
Type ':LatheSyncCaptureTest'
Sleep 500ms
Enter
Wait+Screen@120s /sync succeeded/
Sleep 1500ms
Type ' tf'                # <leader>tf = Run File Tests (neotest + Lathe's adapter)
Wait+Screen@60s /2 passed/
Sleep 3000ms

# --- quit without saving: the project's files are as they were ---
Type ':qa!'
Sleep 300ms
Enter
Type 'clear' Enter
Type 'git status'
Sleep 400ms
Enter
Wait+Screen@10s /working tree clean/
Sleep 3500ms              # read "nothing to commit, working tree clean"
