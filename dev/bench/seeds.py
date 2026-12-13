"""A clone of a task's repository per base, synced with Lathe at that base.

A user's new task starts in a worktree of a main checkout they synced beforehand. A run's worktree is made
from this clone, so Lathe seeds it from a build of the same commit, as it would for that user, not from the
bench's own clone at some other commit (whose differing build files would make every run wait for a sync).
Both arms run from it: the baseline sees the same checkout, and its own Maven builds ignore `.lathe/`.
"""

import shutil
import subprocess
from pathlib import Path

import benchlib

SEEDS_DIR = benchlib.WORK_DIR / "seeds"
SYNC_TIMEOUT_S = 3600
READY = "bench-seed-captured"  # in .lathe/: the base the seed was synced at, written last

# The Maven arguments a developer of the project builds with, kept in `.mvn/maven.config` as Lathe's Maven
# guide advises, so its sync and the agent's own builds both use them. Helidon's own tests are in modules
# only its `tests` profile builds.
MAVEN_CONFIG = {"helidon": "-Ptests"}


def seed_path(task: dict) -> Path:
    return SEEDS_DIR / ("%s-%s" % (task["repo"], task["base"][:10]))


def ensure_seed(task: dict) -> Path:
    """The task's seed clone, made and synced the first time a task at that base needs it."""
    dest = seed_path(task)
    marker = dest / ".lathe" / READY
    if marker.is_file():
        return dest
    origin = benchlib.repo_path(task["repo"])
    if dest.exists():
        shutil.rmtree(dest)
    SEEDS_DIR.mkdir(parents=True, exist_ok=True)
    # --shared borrows the origin's objects, so the clone is quick and still has every PR commit in it.
    benchlib.git(SEEDS_DIR, "clone", "-q", "--shared", "--no-checkout", str(origin), str(dest))
    benchlib.git(dest, "checkout", "-q", "--detach", task["base"])
    config = MAVEN_CONFIG.get(task["repo"])
    if config:
        (dest / ".mvn").mkdir(exist_ok=True)
        (dest / ".mvn" / "maven.config").write_text(config + "\n", encoding="utf-8")
        with open(dest / ".git" / "info" / "exclude", "a", encoding="utf-8") as exclude:
            exclude.write("/.mvn/maven.config\n")
    # The origin's sync script brings Lathe into the build without editing it; run from the seed's own
    # .lathe/, it syncs the seed. With --tests it is the first build Lathe's guide gives, which also
    # captures each module's test launch, as a user's own `mvn test` or `mvn install` of main does: without
    # it, every run's first run_test would be sent off to capture one.
    (dest / ".lathe").mkdir(exist_ok=True)
    script = dest / ".lathe" / "lathe-sync.sh"
    shutil.copyfile(origin / ".lathe" / "lathe-sync.sh", script)
    log = dest.with_suffix(".sync.log")
    with open(log, "w", encoding="utf-8") as out:
        done = subprocess.run(["sh", str(script), "--tests"], cwd=str(dest), env=benchlib.java_env(origin),
                              stdout=out, stderr=subprocess.STDOUT, timeout=SYNC_TIMEOUT_S)
    if done.returncode or not (dest / ".lathe" / "workspace.json").is_file():
        raise RuntimeError("the seed %s did not sync (exit %d): see %s" % (dest, done.returncode, log))
    marker.write_text(task["base"] + "\n", encoding="utf-8")
    return dest


def prepare_worktree(task: dict, worktree: Path):
    """What the seed keeps outside git that a worktree needs too: the project's Maven arguments."""
    config = MAVEN_CONFIG.get(task["repo"])
    if config:
        (worktree / ".mvn").mkdir(exist_ok=True)
        (worktree / ".mvn" / "maven.config").write_text(config + "\n", encoding="utf-8")
