#!/usr/bin/env bash
# How many tests an sbt run actually reported, from a log.
#
# Prints three lines to stdout -- `suites=N`, `summary=N`, `total=N` -- and a
# note to stderr when the two counters disagree in the way that means sbt
# replayed a cached test action instead of running one.
#
# Two counters, because each is blind in a different direction and sbt 2's
# action cache is what blinds them. The blindnesses are disjoint, which is the
# whole reason taking the maximum is sound rather than a fudge:
#
#   per-suite  munit's own `finished:` lines, one per suite that reported.
#              Accurate whenever the tests run, and *absent entirely* when the
#              whole test task is replayed -- the framework never runs, so it
#              emits nothing. Observed: `primaOrtools/testFull` on JDK 25
#              printed `Passed: Total 10` with no framework lines at all, and a
#              guard reading only these called it zero tests.
#   summary    sbt's own `Passed: Total`. Present on a replay and correct there.
#              Undercounts when the cache is *partially* warm, where some tasks
#              re-ran and others did not -- observed at 613 against a true 755,
#              with whole modules reporting short, which is why the aggregate
#              step counted suites in the first place.
#
# A partial cache leaves the per-suite lines complete and the summary short; a
# full replay leaves the summary complete and the per-suite lines missing.
# Neither of the two observed states makes both wrong, so the larger is right in
# each, and zero from both is what "nothing ran" looks like.
#
# Two limits, stated rather than glossed:
#
#   - The maximum is a *lower bound*, not a count. A mixed state -- some modules
#     replayed and others partially cached -- could leave both counters short
#     and under-report. That would read as a floor failure rather than as a
#     silent pass, which is the safe direction, and the note below is what makes
#     it diagnosable.
#   - A replay means the tests did not execute in this job. They executed when
#     the cache entry was made, for inputs that hash the same, which is why this
#     is accepted rather than failed. In CI no leg can replay another's results:
#     the sbt cache restored there (ci.yml, the test job) is keyed per JDK and
#     leaves out `~/.cache/sbt`, where sbt 2 keeps its action cache on Linux, so
#     every run starts with an empty one. setup-java's `cache: sbt`, used before,
#     keyed on the build files alone, with no JDK in the key.

#
# ==sbt 2.1==
#
# sbt 2.1.0 no longer prints `Passed: Total`, so on it `summary` is always 0 and
# `total` is the per-suite count alone. Its replacement, `passed: total N, ...,
# cached M`, is deliberately *not* read: N counts test classes, not tests --
# measured, `primaOrtools/testFull` printed `passed: total 3` over 3 suites and
# 17 tests -- so summing it would put a suite count beside a test count. That
# leaves a full replay uncountable, and on 2.1 `testFull`, which is what every
# CI step runs, was not replayed: three repeat runs over a warm cache all ran
# the frameworks and reported `cached 0`. Plain `test` does replay (`cached 3`,
# no framework lines), and reads 0 here, which fails the floor rather than
# passing it.
#
# Usage: count_tests.sh <log-file>
set -euo pipefail

log=${1:?usage: count_tests.sh <log-file>}

# Checked, because the failure mode otherwise is a lie. A path that does not
# exist makes every grep below match nothing, `|| true` swallows the exit, awk
# prints 0, and the caller reports "either the suite shrank or something stopped
# running" -- a diagnosis about the test suite for what is a typo in a filename.
#
# `-f` as well as `-r`, because `-r` alone is true of a directory and grep's
# "Is a directory" goes down that same swallowed path to the same false zero.
[ -f "$log" ] && [ -r "$log" ] || { echo "count_tests.sh: cannot read $log" >&2; exit 1; }

# `|| true` on each: a grep that matches nothing exits 1, which under `pipefail`
# and `set -e` would abort here -- and matching nothing is precisely the case
# being measured.
suites=$(grep -oE 'finished: [0-9]+ failed, [0-9]+ ignored, [0-9]+ total' "$log" \
  | grep -oE '[0-9]+ total' \
  | grep -oE '^[0-9]+' \
  | awk '{ sum += $1 } END { print sum + 0 }' || true)
summary=$(grep -oE 'Passed: Total [0-9]+' "$log" \
  | grep -oE '[0-9]+$' \
  | awk '{ sum += $1 } END { print sum + 0 }' || true)

suites=${suites:-0}
summary=${summary:-0}

if [ "$suites" -ge "$summary" ]; then total=$suites; else total=$summary; fi

if [ "$suites" -eq 0 ] && [ "$summary" -gt 0 ]; then
  echo "note: no per-suite lines but sbt reported $summary -- sbt replayed a cached test action rather than running one" >&2
fi

echo "suites=$suites"
echo "summary=$summary"
echo "total=$total"
