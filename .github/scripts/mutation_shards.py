#!/usr/bin/env python3
"""Split the weekly PIT run into shards, and judge their reports as one score (#2315).

The run over the whole library outgrew the six hours GitHub gives a job on its runners: it was cut
off at its limit of 300 minutes from 2026-11-15 on, and a run that is cut off computes no score. So
mutation.yml mutates a part of the classes in each of several jobs, all with the whole test suite,
and this script decides the parts and adds the reports up.

A shard's verdicts are those a full run would reach: PIT sends every test class to its coverage pass
however few classes it mutates (2645 of 2645 for two target classes, 1.30.2), so each mutant meets
the same tests. What it cannot do is judge the threshold, which is one number over all classes: a
shard runs with -Dpit.mutationThreshold=0, and the threshold in async-test-lib/pom.xml is judged here.

The parts are computed from the sources, so every job of a run finds the same ones without talking to
the others. A class goes with its nested classes, which share a source file.

Usage:
    mutation_shards.py <repo-root> targets <shard> <of>        one shard's -DtargetClasses value
    mutation_shards.py <repo-root> score <reports-dir> <of>    add up pit-shard-<n>/mutations.xml, judge the score
    mutation_shards.py <repo-root> --self-test                 the split and the sum on known input
"""
import re
import sys
import tempfile
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

MODULE = "async-test-lib"
SOURCES = f"{MODULE}/src/main/java"
POM = f"{MODULE}/pom.xml"
THRESHOLD = re.compile(r"<pit\.mutationThreshold>(\d+)</pit\.mutationThreshold>")
COMMENT = re.compile(r"/\*.*?\*/|//[^\n]*", re.DOTALL)
TOP_LEVEL = re.compile(r"^(?:(?:public|final|abstract|sealed|non-sealed|strictfp)\s+)*"
                       r"(?:class|interface|enum|record|@interface)\s+(\w+)", re.MULTILINE)
WORST = 25


def weights(repo_root):
    """{top-level class fqn: characters of code}; the mutants of a class grow with its code."""
    root = repo_root / SOURCES
    found = {}
    for source in root.rglob("*.java"):
        if source.stem in ("package-info", "module-info"):
            continue
        code = COMMENT.sub("", source.read_text(encoding="utf-8"))
        found[".".join(source.relative_to(root).with_suffix("").parts)] = len("".join(code.split()))
    return found


def split(sizes, of):
    """The classes of each shard: the largest first, each to the shard with the least so far."""
    shards = [[] for _ in range(of)]
    loads = [0] * of
    for name, size in sorted(sizes.items(), key=lambda item: (-item[1], item[0])):
        least = loads.index(min(loads))
        shards[least].append(name)
        loads[least] += size
    return shards


def target_classes(names):
    """The -DtargetClasses value: each class and its nested ones, and no class whose name starts the same."""
    return ",".join(f"{name},{name}$*" for name in sorted(names))


def threshold(pom_text):
    match = THRESHOLD.search(pom_text)
    if not match:
        raise ValueError(f"{POM} has no <pit.mutationThreshold>")
    return int(match.group(1))


def percent(detected, total):
    """The score as PIT rounds it for its own threshold, so the split does not move the gate."""
    return int(100 * detected / total + 0.5) if total else 0


def judge(reports, shards, minimum):
    """(sentences for the log, sentences for what is wrong).

    reports is one list of (class fqn, status, detected) per shard, or None where a report is missing.
    """
    log, errors = [], []
    detected, total = Counter(), Counter()
    statuses = Counter()
    for number, (report, names) in enumerate(zip(reports, shards), start=1):
        if report is None:
            errors.append(f"shard {number} left no mutations.xml: it failed or was cut off, so its "
                          f"{len(names)} classes have no score, and neither has the run")
            continue
        if not report:
            errors.append(f"shard {number} mutated nothing")
        strangers = {cls.split("$")[0] for cls, _, _ in report} - set(names)
        if strangers:
            errors.append(f"shard {number} mutated classes of another shard, which would count twice: "
                          f"{sorted(strangers)[:5]}")
        killed = 0
        for cls, status, was_detected in report:
            top = cls.split("$")[0]
            total[top] += 1
            statuses[status] += 1
            if was_detected:
                detected[top] += 1
                killed += 1
        log.append(f"shard {number}: {killed} of {len(report)} mutants detected ({percent(killed, len(report))}%), "
                   f"{len(names)} classes")
    all_detected, all_mutants = sum(detected.values()), sum(total.values())
    log.append(f"all: {all_detected} of {all_mutants} mutants detected ({percent(all_detected, all_mutants)}%); "
               + ", ".join(f"{status} {count}" for status, count in sorted(statuses.items())))
    log.append(f"the {WORST} classes with the most undetected mutants:")
    for name in sorted(total, key=lambda cls: (detected[cls] - total[cls], cls))[:WORST]:
        log.append(f"  {total[name] - detected[name]:5} of {total[name]:5}  {name}")
    if not errors and percent(all_detected, all_mutants) < minimum:
        errors.append(f"mutation score of {percent(all_detected, all_mutants)} is below the threshold of {minimum} "
                      f"in {POM}")
    return log, errors


def read_report(path):
    if not path.is_file():
        return None
    return [(m.findtext("mutatedClass", ""), m.get("status", ""), m.get("detected") == "true")
            for m in ET.parse(path).getroot().findall("mutation")]


def self_test(repo_root):
    failures = []

    def expect(condition, what):
        if not condition:
            failures.append(what)

    shards = split({"a": 50, "b": 30, "c": 30, "d": 10}, 2)
    expect(shards == [["a", "d"], ["b", "c"]], f"the largest go first, to the shard with the least: {shards}")
    expect(target_classes(["p.B", "p.A"]) == "p.A,p.A$*,p.B,p.B$*", "a class goes with its nested ones only")

    def report(cls, killed, survived):
        return [(cls, "KILLED", True)] * killed + [(cls, "SURVIVED", False)] * survived

    names = [["p.A"], ["p.B"]]
    log, errors = judge([report("p.A", 9, 1) + report("p.A$In", 1, 0), report("p.B", 5, 4)], names, 75)
    expect(not errors, f"15 of 20 meets 75: {errors}")
    expect(any("15 of 20" in line for line in log), f"the shards are added up: {log}")
    expect(judge([report("p.A", 1, 0), report("p.B", 5, 5)], names, 75)[1], "6 of 11 is below 75")
    expect(any("shard 2 left no" in e for e in judge([report("p.A", 9, 0), None], names, 75)[1]),
           "a missing report fails whatever the others score")
    expect(any("mutated nothing" in e for e in judge([report("p.A", 9, 0), []], names, 75)[1]), "so does an empty one")
    expect(any("another shard" in e for e in judge([report("p.A", 9, 0), report("p.A", 9, 0)], names, 75)[1]),
           "a class in two reports would count twice")
    expect(percent(755, 1000) == 76 and percent(754, 1000) == 75, "rounded as PIT rounds")

    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "mutations.xml"
        path.write_text("<mutations><mutation detected='true' status='TIMED_OUT'><mutatedClass>p.A$1</mutatedClass>"
                        "</mutation></mutations>", encoding="utf-8")
        expect(read_report(path) == [("p.A$1", "TIMED_OUT", True)], f"the report is read: {read_report(path)}")
        expect(read_report(Path(tmp) / "gone.xml") is None, "a report that is not there is not an empty one")

    sizes = weights(repo_root)
    expect(len(sizes) > 300, f"the scan sees the library: {len(sizes)} classes")
    for of in (1, 8):
        parts = split(sizes, of)
        expect(sorted(name for part in parts for name in part) == sorted(sizes), f"{of} shards hold each class once")
    heaviest = max(sum(sizes[name] for name in part) for part in split(sizes, 8))
    expect(heaviest < 1.2 * sum(sizes.values()) / 8, f"no shard holds much more code than the others: {heaviest}")
    for source in (repo_root / SOURCES).rglob("*.java"):
        others = set(TOP_LEVEL.findall(COMMENT.sub("", source.read_text(encoding="utf-8")))) - {source.stem}
        expect(not others, f"{source.name} declares {others} beside its own class, which no shard would mutate")
    minimum = threshold((repo_root / POM).read_text(encoding="utf-8"))
    expect(50 <= minimum <= 100, f"the pom's threshold is read: {minimum}")

    for failure in failures:
        print(f"SELF-TEST FAILED: {failure}")
    print(f"self-test: {'FAILED' if failures else 'passed'}")
    return 1 if failures else 0


def main(args):
    if len(args) == 2 and args[1] == "--self-test":
        return self_test(Path(args[0]))
    if len(args) != 4 or args[1] not in ("targets", "score"):
        print(__doc__)
        return 2
    repo_root, of = Path(args[0]), int(args[3])
    shards = split(weights(repo_root), of)
    if args[1] == "targets":
        print(target_classes(shards[int(args[2]) - 1]))
        return 0
    reports = [read_report(Path(args[2]) / f"pit-shard-{number}" / "mutations.xml") for number in range(1, of + 1)]
    log, errors = judge(reports, shards, threshold((repo_root / POM).read_text(encoding="utf-8")))
    print("\n".join(log))
    for error in errors:
        print(f"::error::{error}")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
