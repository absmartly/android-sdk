"""Checks that the vendored cross-SDK scenarios match absmartly/cross-sdk-tests at the pinned commits.

Each fixture records the upstream commit it was copied from. This fetches test_scenarios_complete.json
at that commit and compares the selected scenarios with the vendored ones, so an edit to a copy, or a
commit label that does not match its content, fails CI. To update a fixture, regenerate it from a
newer commit with --update <fixture> <commit>, where <fixture> is a key of FIXTURES.

The comparison is exact: object keys must be in the same order (switchbackClusters' order selects
the serving unit) and numbers must have the same JSON type (a cluster value 3.0 is not 3).
"""

import json
import os
import sys
import urllib.request

DIRECTORY = "android-sdk/src/test/resources/cross-sdk/"
URL = "https://api.github.com/repos/absmartly/cross-sdk-tests/contents/test_scenarios_complete.json?ref={commit}"

FIXTURES = {
    "assignment_rules_semver_scenarios.json": ((230, 253), (300, 332)),
    "holdout_scenarios.json": ((203, 227),),
    "switchback_scenarios.json": ((400, 425),),
}


def describe(ranges):
    return " and ".join("%d-%d" % r for r in ranges)


def strict(value):
    """A comparable form of parsed JSON that keeps object key order (json keeps it in the dict) and
    tells 3 from 3.0 and true from 1, which == does not."""
    if isinstance(value, dict):
        return ("object", tuple((key, strict(item)) for key, item in value.items()))
    if isinstance(value, list):
        return ("array", tuple(strict(item) for item in value))
    return (type(value).__name__, value)


def selected(scenarios, ranges):
    def number(scenario):
        return int(scenario["name"].split(" ", 1)[0])

    return [s for s in scenarios if any(lo <= number(s) <= hi for lo, hi in ranges)]


_downloaded = {}


def upstream(commit, ranges):
    if commit not in _downloaded:
        headers = {"Accept": "application/vnd.github.raw"}
        if os.environ.get("GITHUB_TOKEN"):
            headers["Authorization"] = "Bearer " + os.environ["GITHUB_TOKEN"]
        request = urllib.request.Request(URL.format(commit=commit), headers=headers)
        with urllib.request.urlopen(request, timeout=60) as response:
            _downloaded[commit] = json.load(response)
    return selected(_downloaded[commit], ranges)


def update(name, commit):
    ranges = FIXTURES[name]
    scenarios = upstream(commit, ranges)
    if not scenarios:
        print("%s: cross-sdk-tests@%s has no scenarios %s, fixture left unchanged"
              % (name, commit, describe(ranges)), file=sys.stderr)
        return False
    fixture = {
        "source": "absmartly/cross-sdk-tests test_scenarios_complete.json, scenarios " + describe(ranges),
        "commit": commit,
        "scenarios": scenarios,
    }
    with open(DIRECTORY + name, "w", encoding="utf-8") as f:
        json.dump(fixture, f, indent=1, ensure_ascii=False)
        f.write("\n")
    return True


def check(name):
    ranges = FIXTURES[name]
    with open(DIRECTORY + name, encoding="utf-8") as f:
        fixture = json.load(f)
    expected = upstream(fixture["commit"], ranges)
    if strict(fixture["scenarios"]) != strict(expected) or not expected:
        vendored = {s["name"]: strict(s) for s in fixture["scenarios"]}
        pinned = {s["name"]: strict(s) for s in expected}
        print("%s: the vendored scenarios differ from cross-sdk-tests@%s" % (name, fixture["commit"]))
        for scenario in sorted(set(vendored) | set(pinned)):
            if scenario not in pinned:
                print("  only in the fixture: " + scenario)
            elif scenario not in vendored:
                print("  only upstream: " + scenario)
            elif vendored[scenario] != pinned[scenario]:
                print("  changed: " + scenario)
        return False
    print("%s: %d scenarios match cross-sdk-tests@%s" % (name, len(expected), fixture["commit"]))
    return True


USAGE = "usage: %s [--update <fixture> <commit>], <fixture> one of: %s"


def main(argv):
    if len(argv) == 4 and argv[1] == "--update" and argv[2] in FIXTURES:
        return 0 if update(argv[2], argv[3]) else 1
    if len(argv) != 1:
        print(USAGE % (argv[0], ", ".join(FIXTURES)), file=sys.stderr)
        return 2
    unchecked = sorted(set(n for n in os.listdir(DIRECTORY) if n.endswith(".json")) - set(FIXTURES))
    for name in unchecked:
        print("%s: vendored fixture has no entry in FIXTURES, so it is never checked" % name)
    results = [check(name) for name in FIXTURES]
    return 0 if all(results) and not unchecked else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
