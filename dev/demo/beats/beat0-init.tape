# Beat 0 — Set up through the build. Narration captions (burned in post-render), see beat0-init.ass:
#   (1) "spring-petclinic — Lathe registered in .mvn/extensions.xml"
#   (2) "One build: compiles every module, records test launches, skips the tests"
#   (3) "It writes the .lathe/ workspace, which git ignores"
#   (4) "Open a file — Lathe starts by itself"  (5) "Go to definition"
# Part of the Lathe demo; see dev/demo/demo-script.md. Run from the repo root after ./dev/demo/prepare.sh.
#   vhs dev/demo/beats/beat0-init.tape
#
# Story: a fresh clone of a project whose build registers Lathe (prepare.sh commits the
# .mvn/extensions.xml to the warm clone, so every clone of it has the registration). Show the file,
# run the first build the README gives (quiet, its wait cut), list .lathe/, open a file: the server
# starts with no editor command.
# The clone is a local clone of prepare.sh's warmed one, so the dependencies are already in ~/.m2.
Output "docs/videos/beat0-init.mp4"
Require nvim

Set Shell "bash"
Set FontFamily "Monaco, Cascadia Mono NF"
Set FontSize 24
Set Width 1800
Set Height 1080
Set Padding 30
Set TypingSpeed 35ms

# --- hidden setup: isolated config + Lathe client from checkout; a fresh clone with no .lathe/.
# The `|| exit 1` guards mean a missing clone yields an empty clip, never a stray rm or build. ---
Hide
Type 'R="$PWD"' Enter
Type 'source "$R/dev/demo/env.sh"' Enter
# The build takes every core; niced (Maven, nvim and the server inherit it), it leaves VHS's
# headless browser more CPU. Timing still depends on the machine's load: every step waits on the
# screen, not a fixed time, and the published cut is recorded on a quiet machine.
Type 'renice -n 15 $$ >/dev/null' Enter
Type 'test -f "$PETCLINIC/.mvn/extensions.xml" || exit 1' Enter
Type 'rm -rf "$PETCLINIC_FRESH" && git clone -q "$PETCLINIC" "$PETCLINIC_FRESH"' Enter
Type 'cd "$PETCLINIC_FRESH" || exit 1' Enter
# petclinic's git-commit-id step prints the git user's name and email: keep the recorder's off camera.
Type 'git config user.name demo && git config user.email demo@example.com' Enter
Type 'clear' Enter
Show

# --- the registration the project committed ---
Type 'cat .mvn/extensions.xml'
Sleep 300ms
Enter
Wait+Screen@10s /lathe-maven-extension/
Sleep 3000ms              # read the extension entry

# --- the first build, as the README gives it, quiet: Maven's scrolling log would cost the GIF
# megabytes. The wait is cut (hidden), then `ls .lathe` shows what the build wrote. ---
Type './mvnw -q clean test -Dlathe.capture.only=true'
Sleep 500ms
Enter
Sleep 1500ms
Hide
# The prompt on the last line: Wait+Screen reads the top rows of the buffer, which output can
# scroll past.
Wait+Line@240s /^>\s*$/
Show
Sleep 500ms
Type 'ls .lathe'
Sleep 300ms
Enter
Wait+Screen@10s /lathe-launcher/
Sleep 3000ms              # read the workspace the build wrote
Hide
Type 'clear' Enter
Show

# --- open a class: the server starts with no command ---
Type@10ms 'nvim -n src/main/java/org/springframework/samples/petclinic/owner/Owner.java'
Sleep 400ms
Enter
Wait+Screen@90s /workspace ready/
Sleep 1500ms              # dwell on "workspace ready"

# --- prove it: go to definition on `Person` (`public class Owner extends Person`) ---
Type '50G'
Type '_'
Type '$'
Type 'b'
Sleep 500ms
Type 'gd'
Wait+Screen@20s /class Person extends BaseEntity/
Sleep 3500ms              # dwell on Person.java
