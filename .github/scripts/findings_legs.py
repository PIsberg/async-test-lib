#!/usr/bin/env python3
"""Choose which regression builds findings-regressions.yml runs, as its job matrix (#2129).

Each leg resolves a third-party project's whole dependency tree, and Maven Central answers 429 when
all of them do so on every push, which spilled into required workflows. So a pull request runs only
the builds it can change:

- a file under async-findings/regressions/<build>/ selects that build;
- a changed property of versions/pom.xml selects the builds whose pom reads it, also through
  another property;
- a change that reaches most builds (a property more than half of them read, usefulness-support/, the
  workflow, this script) runs SAMPLE: one build per JDK. The nightly run covers the rest;
- a change no build can feel, such as a version none of them reads, runs the first of SAMPLE, so the
  workflow has a leg to report.

Any other event runs every build, or the builds named by --builds (the usefulness-builds input).

A leg's JDK is the maven.compiler.release its pom declares, so a new build directory is a new leg with
nothing to register, unless it brings a JDK no other build has: SAMPLE then needs a build on it.

Usage: findings_legs.py --event EVENT [--base REV] [--builds a,b]   prints {"include": [...]}
       findings_legs.py --self-test
"""

import argparse
import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path

REGRESSIONS = "async-findings/regressions"
VERSIONS = "versions/pom.xml"

# One small build per JDK the builds use: enough to show that a change to the shared parts works.
SAMPLE = ("thrift", "tupl", "helidon")

PROPERTY = re.compile(r"<([A-Za-z][\w.-]*)>([^<]*)</\1>")
REFERENCE = re.compile(r"\$\{([\w.-]+)\}")
BUILD_NAME = re.compile(r"[a-z0-9-]+")
RELEASE = re.compile(r"<maven\.compiler\.release>\s*(\d+)\s*</maven\.compiler\.release>")


def builds(root):
    """Every regression build's pom text, by directory name."""
    return {pom.parent.name: pom.read_text(encoding="utf-8")
            for pom in sorted((root / REGRESSIONS).glob("*/pom.xml"))}


def without_comments(xml):
    return re.sub(r"<!--.*?-->", "", xml, flags=re.S)


def properties(versions_pom):
    """The leaf elements of the versions pom, which holds properties and little else."""
    return dict(PROPERTY.findall(without_comments(versions_pom)))


def changed_properties(before, after):
    """Names whose value differs, with every property that reads one of them."""
    old, new = properties(before), properties(after)
    changed = {name for name in old.keys() | new.keys() if old.get(name) != new.get(name)}
    grew = True
    while grew:
        readers = {name for name, value in new.items() if changed & set(REFERENCE.findall(value))}
        grew = not readers <= changed
        changed |= readers
    return changed


def select(poms, changed_files, before, after):
    """The builds a pull request that changed these files has to run."""
    selected = set()
    shared = False
    for path in changed_files:
        parts = path.split("/")
        if path.startswith(REGRESSIONS + "/") and len(parts) > 3:
            if parts[2] in poms:  # a deleted build has no leg
                selected.add(parts[2])
        elif path == VERSIONS:
            for name in changed_properties(before, after):
                readers = {b for b, pom in poms.items() if "${" + name + "}" in without_comments(pom)}
                if 2 * len(readers) > len(poms):
                    shared = True
                else:
                    selected |= readers
        elif (path.startswith(("async-findings/usefulness-support/", ".github/scripts/"))
              or path == ".github/workflows/findings-regressions.yml"):
            shared = True
    if shared:
        selected |= set(SAMPLE) & poms.keys()
    return selected or {SAMPLE[0]}


def named(poms, wanted):
    """The builds a dispatch names, refusing a misspelt one: it would run nothing and pass."""
    names = wanted.split(",")
    unknown = [name for name in names if name not in poms]
    if unknown:
        sys.exit("::error::usefulness-builds must name regression builds, comma-separated with no spaces;"
                 " not a build: %s" % ", ".join(repr(name) for name in unknown))
    return set(names)


def matrix(poms, selected):
    legs = []
    for build in sorted(selected):
        if not BUILD_NAME.fullmatch(build):  # it becomes part of a shell command and an artifact name
            sys.exit("::error::%s/%r: a build's name is lower case letters, digits and hyphens"
                     % (REGRESSIONS, build))
        release = RELEASE.search(without_comments(poms[build]))
        if not release:
            sys.exit("::error::%s/%s/pom.xml declares no maven.compiler.release, the JDK its leg runs on"
                     % (REGRESSIONS, build))
        legs.append({"build": build, "java-version": release.group(1)})
    if not legs:
        sys.exit("::error::no regression build selected")
    return {"include": legs}


def git(root, *args):
    return subprocess.run(["git", "-C", str(root), *args], check=True, capture_output=True,
                          encoding="utf-8").stdout


def self_test():
    def pom(*names, release="21"):
        return ("<project><properties><maven.compiler.release>%s</maven.compiler.release></properties>%s</project>"
                % (release, "".join("<version>${%s}</version>" % name for name in names)))

    def versions(**values):
        return "<properties>%s</properties>" % "".join(
            "<%s>%s</%s>" % (k.replace("_", "."), v, k.replace("_", ".")) for k, v in values.items())

    poms = {"thrift": pom("junit", "thrift.version"), "tupl": pom("junit", release="25"),
            "helidon": pom("junit", release="27"), "ebean": pom("junit", "h2.version"),
            "jberet": pom("junit", "h2.all"), "solr": pom("junit", "solr.version")}
    base = dict(junit="1", thrift_version="1", h2_version="1", h2_all="${h2.version}", solr_version="1")
    sample = set(SAMPLE)

    def check(what, files, expected, **changes):
        got = select(poms, files, versions(**base), versions(**{**base, **changes}))
        assert got == expected, "%s: expected %s, got %s" % (what, sorted(expected), sorted(got))

    check("a build's own file", ["async-findings/regressions/solr/src/test/java/A.java"], {"solr"})
    check("two builds", ["async-findings/regressions/solr/pom.xml", "async-findings/regressions/ebean/pom.xml"],
          {"solr", "ebean"})
    check("a build and the workflow", ["async-findings/regressions/solr/pom.xml",
                                       ".github/workflows/findings-regressions.yml"], sample | {"solr"})
    check("a build that was deleted", ["async-findings/regressions/gone/pom.xml"], {"thrift"})
    check("a file beside the builds", ["async-findings/regressions/README.md"], {"thrift"})
    check("one library's version", [VERSIONS], {"solr"}, solr_version="2")
    check("a version read through another", [VERSIONS], {"ebean", "jberet"}, h2_version="2")
    check("a version every build reads", [VERSIONS], sample, junit="2")
    check("a shared and an own version", [VERSIONS], sample | {"solr"}, junit="2", solr_version="2")
    check("a version no build reads", [VERSIONS], {"thrift"}, other="2")
    check("only a comment in versions", [VERSIONS], {"thrift"})
    check("the shared runner switch", ["async-findings/usefulness-support/src/test/java/A.java"], sample)
    assert changed_properties("<!-- <a>1</a> -->", "<!-- <a>2</a> -->") == set(), "a comment is no property"
    assert named(poms, "solr,ebean") == {"solr", "ebean"}
    for wrong in ("solr, ebean", "sorl", "solr,"):
        try:
            named(poms, wrong)
        except SystemExit as refused:
            assert "not a build" in str(refused), refused
        else:
            raise AssertionError("accepted %r" % wrong)
    assert matrix(poms, {"tupl", "solr"}) == {"include": [
        {"build": "solr", "java-version": "21"}, {"build": "tupl", "java-version": "25"}]}
    try:
        matrix({"a$(b)": poms["solr"]}, {"a$(b)"})
    except SystemExit as refused:
        assert "a build's name" in str(refused), refused
    else:
        raise AssertionError("accepted a build name the shell would expand")
    with tempfile.TemporaryDirectory() as tmp:
        home = Path(tmp, REGRESSIONS, "solr")
        home.mkdir(parents=True)
        (home / "pom.xml").write_text(poms["solr"], encoding="utf-8")
        assert builds(Path(tmp)) == {"solr": poms["solr"]}

    # The real tree: every build has a JDK, and the sample is there and has each of them.
    real = builds(Path(__file__).resolve().parents[2])
    jdks = {leg["build"]: leg["java-version"] for leg in matrix(real, real)["include"]}
    assert sample <= jdks.keys(), "SAMPLE names a build that is gone: %s" % sorted(sample - jdks.keys())
    assert {jdks[b] for b in SAMPLE} == set(jdks.values()), "SAMPLE misses a JDK of %s" % sorted(set(jdks.values()))
    print("self-test passed (%d builds)" % len(real))


def main():
    parser = argparse.ArgumentParser(description="Choose the regression builds to run (#2129).")
    parser.add_argument("--event", help="the GitHub event name")
    parser.add_argument("--base", default="HEAD^1", help="the revision a pull request is compared with")
    parser.add_argument("--builds", default="", help="comma-separated builds, instead of every one")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        return
    if not args.event:
        parser.error("--event is required")
    root = Path(git(Path.cwd(), "rev-parse", "--show-toplevel").strip())
    poms = builds(root)
    if args.event == "pull_request":
        files = git(root, "diff", "--name-only", "--no-renames", args.base, "HEAD").splitlines()
        selected = select(poms, files, git(root, "show", "%s:%s" % (args.base, VERSIONS)),
                          (root / VERSIONS).read_text(encoding="utf-8"))
    else:
        selected = named(poms, args.builds) if args.builds else set(poms)
    print("%d of %d builds" % (len(selected), len(poms)), file=sys.stderr)
    print(json.dumps(matrix(poms, selected)))


if __name__ == "__main__":
    main()
