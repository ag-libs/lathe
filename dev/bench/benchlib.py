"""Shared helpers for the MCP-value benchmark: tasks, repositories, JDKs, Maven, git and diffs.

Nothing here knows about arms or scoring policy; campaign.py, agent.py, scoring.py and gold.py build on it.
"""

import json
import os
import re
import signal
import subprocess
from pathlib import Path

import yaml

BENCH = Path(__file__).resolve().parent
TASKS_DIR = BENCH / "tasks"
RESULTS_DIR = BENCH / "results"
# Where task repositories are looked up by name (a task says `repo: gson`), first match wins.
REPO_ROOTS = [Path(p).expanduser() for p in os.environ.get("BENCH_REPOS", "~/git").split(os.pathsep) if p]
# Where run worktrees go; each run gets its own, removed after scoring.
WORK_DIR = Path(os.environ.get("BENCH_WORK", "~/work/bench")).expanduser()


def load_task(task_id_or_dir) -> dict:
    d = Path(task_id_or_dir)
    if not d.is_dir():
        d = TASKS_DIR / str(task_id_or_dir)
    task = yaml.safe_load((d / "task.yaml").read_text(encoding="utf-8"))
    task["dir"] = d.resolve()
    for key in ("id", "repo", "base", "kind", "axis", "prompt"):
        if key not in task:
            raise ValueError("%s: task.yaml has no %r" % (d, key))
    if task["id"] != d.name:
        raise ValueError("%s: id %r differs from its directory name" % (d, task["id"]))
    return task


def all_task_ids() -> list:
    return sorted(p.name for p in TASKS_DIR.iterdir() if (p / "task.yaml").is_file())


def repo_path(name: str) -> Path:
    for root in REPO_ROOTS:
        candidate = root / name
        if (candidate / ".git").exists():
            return candidate
    raise FileNotFoundError("repository %r not found under BENCH_REPOS=%s" % (name, os.pathsep.join(map(str, REPO_ROOTS))))


def java_home(repo: Path) -> Path:
    """The JDK the repository's Lathe sync recorded: the one both arms and the scorer build with."""
    recorded = repo / ".lathe" / "java-home"
    if not recorded.is_file():
        raise FileNotFoundError("%s has no .lathe/java-home: set the repository up with Lathe first" % repo)
    return Path(recorded.read_text(encoding="utf-8").strip())


def plain_maven() -> str:
    """Plain serial Maven for scoring and gold sets: BENCH_MVN, else the newest wrapper download, else `mvn`."""
    if os.environ.get("BENCH_MVN"):
        return os.environ["BENCH_MVN"]
    dists = sorted(Path.home().glob(".m2/wrapper/dists/apache-maven-*/*/bin/mvn"), key=_maven_version)
    return str(dists[-1]) if dists else "mvn"


def _maven_version(path: Path):
    m = re.search(r"apache-maven-([\d.]+)", str(path))
    return tuple(int(x) for x in m.group(1).split(".") if x) if m else ()


def java_env(repo: Path) -> dict:
    jdk = java_home(repo)
    env = dict(os.environ)
    env.update(JAVA_HOME=str(jdk), PATH="%s/bin%s%s" % (jdk, os.pathsep, env["PATH"]))
    return env


def run_maven(repo_for_jdk: Path, cwd: Path, args: list, timeout: int = 1800) -> subprocess.CompletedProcess:
    """Maven, ended with every process it started (a hung test fork included) once `timeout` passes.

    A timed-out build returns exit 124 with what it printed, so a test that hangs counts as failing."""
    command = [plain_maven(), *args]
    process = subprocess.Popen(command, cwd=str(cwd), env=java_env(repo_for_jdk), stdout=subprocess.PIPE,
                               stderr=subprocess.PIPE, text=True, start_new_session=True)
    try:
        out, err = process.communicate(timeout=timeout)
        return subprocess.CompletedProcess(command, process.returncode, out, err)
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGKILL)
        out, err = process.communicate()
        return subprocess.CompletedProcess(command, 124, (out or "") + "\n[bench] timed out after %ds" % timeout,
                                           err)


def git(cwd: Path, *args, check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(["git", "-C", str(cwd), *args], capture_output=True, text=True, check=check)


def add_worktree(repo: Path, dest: Path, base: str, branch: str = None) -> str:
    remove_worktree(repo, dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    if branch:
        git(repo, "worktree", "add", "-q", "-b", branch, str(dest), base)
    else:
        git(repo, "worktree", "add", "-q", "--detach", str(dest), base)
    return git(dest, "rev-parse", "HEAD").stdout.strip()


def remove_worktree(repo: Path, dest: Path):
    git(repo, "worktree", "remove", "--force", str(dest), check=False)
    git(repo, "worktree", "prune", check=False)


def changed_lines(diff_u0: str) -> set:
    """(path, base line) for every base line a `git diff -U0` removes or rewrites; a pure insertion counts as
    the base line it follows, so an added line next to a site does not hide the site."""
    changed, path = set(), None
    for line in diff_u0.splitlines():
        if line.startswith("--- a/"):
            path = line[6:]
        elif line.startswith("--- /dev/null"):
            path = None
        m = re.match(r"@@ -(\d+)(?:,(\d+))? ", line)
        if m and path:
            start, count = int(m.group(1)), int(m.group(2) if m.group(2) is not None else 1)
            changed |= {(path, n) for n in range(start, start + max(count, 1))} if count else {(path, start)}
    return changed


def changed_files(diff: str) -> set:
    return set(re.findall(r"^\+\+\+ b/(.+)$", diff, re.MULTILINE)) | set(re.findall(r"^--- a/(.+)$", diff, re.MULTILINE))


def parse_site(site: str) -> tuple:
    path, _, line = site.rpartition(":")
    return (path, int(line))


def write_json(path: Path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(data, indent=2, default=str), encoding="utf-8")
    tmp.replace(path)


def read_json(path: Path, default=None):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (FileNotFoundError, json.JSONDecodeError):
        return default
