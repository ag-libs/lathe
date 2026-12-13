#!/usr/bin/env python3
"""Build a task's gold set from javac, never from Lathe, so the oracle cannot share Lathe's bugs.

    gold.py calls <repo> <base> <path/File.java:line>... [--mvn-args "..."]
        Marks each named declaration @Deprecated in a scratch worktree (an overload and its overrides:
        a call bound to an unmarked override would not warn), compiles, and prints the declarations and
        every site javac reports as using them (path:line, base lines). javac does not warn inside the
        declaring top-level class, so other lines naming the method there are printed to check by hand.
    gold.py implementors <repo> <base> <fully.qualified.Interface> [--mvn-args "..."]
        Compiles a scratch worktree and lists, with javap, every named class whose own declaration
        implements the interface (anonymous classes and lambdas left out).

Output is YAML-ready lines for task.yaml's gold section. Verify it by hand before admitting a task.
"""

import argparse
import re
import shlex
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import benchlib  # noqa: E402

DEFAULT_MVN_ARGS = "-o -fae test-compile -Dspotless.check.skip=true -Denforcer.skip=true -Dpgpverify.skip=true"
WARNING = re.compile(r"\[WARNING\] (/\S+\.java):\[(\d+),\d+\] (.*deprecat.*)")


SUPPRESSED = re.compile(r'@SuppressWarnings\s*\(\s*(value\s*=\s*)?(\{[^}]*\}|"[^"]*")\s*\)')


def scratch(repo: Path, base: str, name: str) -> Path:
    wt = benchlib.WORK_DIR / "gold" / ("%s-%s" % (repo.name, name))
    benchlib.add_worktree(repo, wt, base)
    return wt


def compile_all(repo: Path, wt: Path, mvn_args: str) -> subprocess.CompletedProcess:
    # The added @Deprecated must warn, not fail: a POM's own failOnWarning beats -D, so relax the
    # scratch copy's POMs (only the scratch worktree is touched).
    for pom in wt.rglob("pom.xml"):
        text = pom.read_text(encoding="utf-8")
        relaxed = re.sub(r"<(arg|compilerArg)>\s*-Werror\s*</\1>", "", text)
        relaxed = relaxed.replace("<failOnWarning>true</failOnWarning>", "<failOnWarning>false</failOnWarning>")
        if relaxed != text:
            pom.write_text(relaxed, encoding="utf-8")
    # A call inside @SuppressWarnings("deprecation") would not warn: drop the token in place, so no line moves.
    for source in wt.rglob("*.java"):
        text = source.read_text(encoding="utf-8", errors="surrogateescape")
        unsuppressed = SUPPRESSED.sub(lambda m: m.group(0).replace('"deprecation"', '"bench-gold"'), text)
        if unsuppressed != text:
            source.write_text(unsuppressed, encoding="utf-8", errors="surrogateescape")
    args = shlex.split(mvn_args) + ["-Dmaven.compiler.showDeprecation=true", "-Dmaven.compiler.showWarnings=true",
                                    "-Dmaven.compiler.failOnWarning=false"]
    return benchlib.run_maven(repo, wt, args, timeout=3600)


def base_line(line: int, decl_lines: list) -> int:
    """A scratch-copy line back in base lines: the i-th inserted @Deprecated (ascending) sits at d_i + i."""
    return line - sum(1 for i, d in enumerate(sorted(decl_lines)) if d + i < line)


def calls(repo: Path, base: str, decls: list, mvn_args: str):
    """decls: "path:line" of each declaration to follow, e.g. an overload and its overrides."""
    wt = scratch(repo, base, "calls")
    try:
        marked = {}  # path -> sorted declaration lines, to map warnings back to base lines
        names = set()
        owners = set()  # top-level classes declaring a marked method: the warning names one of them
        for path, decl_line in sorted(map(benchlib.parse_site, decls), key=lambda d: (d[0], -d[1])):
            source = wt / path
            lines = source.read_text(encoding="utf-8").splitlines(keepends=True)
            decl = lines[decl_line - 1]
            name = re.search(r"(\w+)\s*\(", decl)
            if not name:
                sys.exit("%s:%d is not a method declaration: %s" % (path, decl_line, decl.strip()))
            names.add(name.group(1))
            owners.add(Path(path).stem)
            indent = decl[: len(decl) - len(decl.lstrip())]
            lines.insert(decl_line - 1, "%s@Deprecated\n" % indent)
            source.write_text("".join(lines), encoding="utf-8")
            marked.setdefault(path, []).append(decl_line)
        result = compile_all(repo, wt, mvn_args)
        sites = {benchlib.parse_site(d) for d in decls}
        # "[deprecation] register(java.lang.Class<?>) in io.example.Env has been deprecated": only the
        # marked methods count; a codebase may already use other deprecated APIs.
        ours = re.compile(r"\b(%s)\(.*\) in [\w.$]*\b(%s)\b" % ("|".join(map(re.escape, sorted(names))),
                                                             "|".join(map(re.escape, sorted(owners)))))
        for m in WARNING.finditer(result.stdout):
            if not ours.search(m.group(3)):
                continue
            rel = str(Path(m.group(1)).relative_to(wt))
            line = int(m.group(2))
            sites.add((rel, base_line(line, marked.get(rel, []))))
        print("# javac: %d site(s) including the %d declaration(s) of %s (build exit %d)"
              % (len(sites), len(decls), "/".join(sorted(names)), result.returncode))
        print("sites:")
        for rel, line in sorted(sites):
            print('  - "%s:%d"' % (rel, line))
        print("# javac is silent inside a declaring top-level class; these lines name the method there, check by hand:")
        pattern = re.compile(r"\b(%s)\s*\(" % "|".join(map(re.escape, sorted(names))))
        for path in sorted(marked):
            original = benchlib.git(wt, "show", "%s:%s" % (base, path)).stdout.splitlines()
            for n, text in enumerate(original, start=1):
                if pattern.search(text) and (path, n) not in sites:
                    print("#   %s:%d: %s" % (path, n, text.strip()))
        if result.returncode != 0:
            print("# build failed (a module that never compiles is fine if its sites do not matter); tail:")
            print("#   " + "\n#   ".join(result.stdout.splitlines()[-8:]))
    finally:
        benchlib.remove_worktree(repo, wt)


def implementors(repo: Path, base: str, interface: str, mvn_args: str):
    wt = scratch(repo, base, "impl")
    try:
        result = compile_all(repo, wt, mvn_args)
        class_dirs = [d for d in wt.glob("**/target/*classes") if d.is_dir() and ".lathe" not in d.parts]
        found = set()
        javap = str(benchlib.java_home(repo) / "bin" / "javap")
        for d in class_dirs:
            names = [str(p.relative_to(d))[:-6].replace("/", ".") for p in d.rglob("*.class")]
            named = [n for n in names if not re.search(r"\$\d+(\$|$)", n) and not n.endswith("module-info")]
            for chunk in range(0, len(named), 200):
                out = subprocess.run([javap, "-cp", str(d), *named[chunk:chunk + 200]],
                                     capture_output=True, text=True).stdout
                for m in re.finditer(r"^(?:[\w ]*?)(?:class|interface|enum|record) ([\w.$]+)[^\n{]*?implements ([^{\n]+)",
                                     out, re.MULTILINE):
                    supers = [s.split("<")[0].strip() for s in re.split(r",(?![^<]*>)", m.group(2))]
                    if interface in supers:
                        found.add(m.group(1))
        print("# javap: %d named class(es) implementing %s directly (build exit %d)"
              % (len(found), interface, result.returncode))
        print("answers:")
        for name in sorted(found):
            print('  - "%s"' % name)
    finally:
        benchlib.remove_worktree(repo, wt)


def main(argv):
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("calls")
    c.add_argument("repo")
    c.add_argument("base")
    c.add_argument("decls", nargs="+", metavar="path:line")
    c.add_argument("--mvn-args", default=DEFAULT_MVN_ARGS)
    i = sub.add_parser("implementors")
    i.add_argument("repo")
    i.add_argument("base")
    i.add_argument("interface")
    i.add_argument("--mvn-args", default=DEFAULT_MVN_ARGS)
    args = ap.parse_args(argv[1:])
    repo = benchlib.repo_path(args.repo)
    if args.cmd == "calls":
        calls(repo, args.base, args.decls, args.mvn_args)
    else:
        implementors(repo, args.base, args.interface, args.mvn_args)


if __name__ == "__main__":
    main(sys.argv)
