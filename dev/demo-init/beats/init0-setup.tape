# :LatheInit demo, beat 0: install the plugin, then set a project up from Neovim.
# Captions (burned in post-render), see init0-setup.ass:
#   (1) "lathe.nvim — the lazy.nvim spec from the README"
#   (2) "spring-petclinic — no Lathe in its build"
#   (3) ":LatheInit maven — petclinic has both builds"
#   (4) "One build, from Neovim — your build files don't change"
#   (5) "Go to definition"
# Run from the repo root after ./dev/demo/prepare.sh; see dev/demo-init/README.md.
#   vhs dev/demo-init/beats/init0-setup.tape
#
# Story: the plugin spec a user adds, then a fresh clone of a project that has never heard of Lathe.
# Open a file: Lathe says the project isn't set up. :LatheInit runs one build with Lathe brought in
# from outside (-Dmaven.ext.class.path), so the project's files are not changed, and the server
# attaches. The clone is a local clone of prepare.sh's warm one, reset to petclinic's own commit, so
# the registration prepare.sh committed is gone while its dependencies stay in ~/.m2.
Output "docs/videos/init0-setup.mp4"
Require nvim

Set Shell "bash"
Set FontFamily "Monaco, Cascadia Mono NF"
Set FontSize 24
Set Width 1800
Set Height 1080
Set Padding 30
Set TypingSpeed 35ms

# --- hidden setup: isolated config + Lathe client from checkout; the README's spec in a scratch
# folder; a fresh clone with no Lathe registration and no .lathe/. The `|| exit 1` guards mean a
# missing clone yields an empty clip, never a stray rm or build. ---
Hide
Type 'R="$PWD"' Enter
Type 'source "$R/dev/demo/env.sh"' Enter
Type 'renice -n 15 $$ >/dev/null' Enter
Type 'test -d "$PETCLINIC/.git" || exit 1' Enter
Type 'mkdir -p "$LATHE_DEMO_WORK/spec" && awk -f "$R/dev/demo-init/lazy-spec.awk" "$R/README.md" > "$LATHE_DEMO_WORK/spec/lathe.lua"' Enter
Type 'test -s "$LATHE_DEMO_WORK/spec/lathe.lua" || exit 1' Enter
Type 'rm -rf "$PETCLINIC_FRESH" && git clone -q "$PETCLINIC" "$PETCLINIC_FRESH"' Enter
Type 'cd "$PETCLINIC_FRESH" || exit 1' Enter
Type 'git reset -q --hard "$PETCLINIC_COMMIT" && test ! -e .mvn/extensions.xml || exit 1' Enter
# Without its upstream, `git status` in beat 1 says only that the tree is clean.
Type 'git branch -q --unset-upstream' Enter
# petclinic's git-commit-id step prints the git user's name and email: keep the recorder's off camera.
Type 'git config user.name demo && git config user.email demo@example.com' Enter
# The prompt shows no folder, so the spec is printed from the scratch folder, then back to the clone.
Type 'cd "$LATHE_DEMO_WORK/spec" || exit 1' Enter
Type 'clear' Enter
Show

# --- the plugin spec, as the README gives it ---
Type 'cat lathe.lua'
Sleep 300ms
Enter
Wait+Screen@10s /LatheInit/
Sleep 3000ms              # read the spec
Hide
Type 'cd "$PETCLINIC_FRESH" || exit 1' Enter
Type 'clear' Enter
Show

# --- in the petclinic folder, open a class: no language server yet, Lathe says to run :LatheInit ---
Type@10ms 'nvim -n src/main/java/org/springframework/samples/petclinic/owner/Owner.java'
Sleep 400ms
Enter
Wait+Screen@30s /isn't set up yet/
Sleep 2500ms              # read the toast: run :LatheInit, it doesn't change your project

# --- :LatheInit: confirm the root it offers, then the setup build runs and the server attaches ---
Type ':LatheInit maven'
Sleep 500ms
Enter
Wait+Screen@10s /for the Maven build in/
Sleep 2000ms              # the prompt: Maven, the root, Lathe's version
Enter
# Download + `mvnw clean process-test-classes` + attach: waits for the server's toast, not a fixed
# time. VHS captures fewer frames while the build loads the machine, so this stretch plays fast.
Wait+Screen@180s /workspace ready/
Type ':echo ""'           # clear the prompt's text from the command line
Enter
Sleep 1500ms              # dwell on "server set up" + "workspace ready"

# --- prove it: go to definition on `Person` (`public class Owner extends Person`) ---
Type '50G'
Type '_'
Type '$'
Type 'b'
Sleep 500ms
Type 'gd'
Wait+Screen@20s /class Person extends BaseEntity/
Sleep 3000ms              # dwell on Person.java
