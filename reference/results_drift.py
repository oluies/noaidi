"""Diff two directories of golden results and say whether an answer moved.

`schema_drift.py` catches upstream changing the *shape* of a component: an
attribute added, a default changed, a column moved from static to time-varying.
It cannot catch upstream changing an *answer*. A revised linearisation, a
different default tolerance, a fixed sign somewhere in the objective -- none of
those touch the schema, and all of them move the numbers this port is validated
against.

That gap is not hypothetical in the way an unread schema field is. Every
comparison in this repository is against `goldens/results`, generated once from
the pinned PyPSA. If upstream's answer for `unit-commitment` moves from 57,000 to
57,300, nothing says so until someone bumps the pin, and then 741 tests go red at
once with no indication of which change caused it.

So the drift workflow generates results from the newest PyPSA into a scratch
directory and hands both to this.

    python3 reference/results_drift.py reference/goldens/results new-results

Pure stdlib, like `schema_drift.py` and for the same two reasons: it runs on a
checkout with no virtualenv, and it can be tested without installing PyPSA at
all.

Exit status:

    0   nothing moved beyond tolerance
    1   something did, or the two sides disagree structurally
    2   bad usage

==What counts as drift==

Three kinds, and they are not equally interesting:

  structural  A network, section, key, column or row present on one side and not
              the other, or a frame that changed shape. Reported first and
              always fails: a missing frame is upstream having stopped producing
              something this port reads.
  numeric     A number that moved by more than the tolerance below. The point of
              the exercise.
  categorical A string or boolean that changed -- `condition` going from
              "optimal" to anything else, a `converged` flag flipping. Always
              fails, with no tolerance to apply.

==On tolerance==

The expected worry is that the goldens were generated on one machine and the
comparison runs on another, so some of any difference is the floating-point
environment rather than upstream.

Measured, and it is not: regenerating all 22 networks with the *pinned* PyPSA
1.3.0 on macOS/aarch64 -- a different machine and a different architecture from
the one that wrote the goldens -- reproduces every number in every frame
**exactly**. Not within tolerance; identical. At a tolerance of zero the
comparison reports nothing.

So the 1e-9 relative default with a 1e-12 floor is headroom rather than a
measured noise floor, and saying so matters: it is there because one machine pair
agreeing bit-for-bit is not a promise that every future HiGHS or BLAS build will,
and a last-bit difference is not worth waking anyone for. It also sits at the
tightest assertion any suite here makes -- `NewtonRaphsonSuite` compares voltages
at 1e-9 -- so a move large enough to be reported is a move large enough to fail a
test on a pin bump, which is the question worth answering.

If a clean re-run against the pinned version ever does trip it, that is worth
knowing on its own: it means the reproducibility measured above has stopped
holding, and the tolerance is the least interesting part of the news.
"""

from __future__ import annotations

import json
import math
import sys
from pathlib import Path

DEFAULT_RELATIVE = 1e-9
DEFAULT_ABSOLUTE = 1e-12

# Networks whose answers are not reproducible run to run, and what is left worth
# comparing on them.
#
# This is not a tolerance question and no tolerance fixes it. `generate_goldens.py`
# records the measurement under `DEGENERATE_DISPATCH`: PyPSA builds a different
# Kirchhoff cycle basis from one process to the next -- 2372 or 2469 nonzeros over
# the same 364 cycles -- and the degenerate optimum it lands on moves with it.
# Generators differ by up to 750 MW between the two answers while the objective
# agrees to 2e-8 relative. Fixing PYTHONHASHSEED does not pin it. Both answers are
# correct; the network simply has an optimal face rather than an optimal point.
#
# This was not a guess. A first run of this job on a Linux runner reported 67,535
# differences on `scigrid-de` alone with pinned and latest both at 1.3.0 -- no
# upstream change at all -- including a `pf` block that errored where the goldens
# converged and thousands of `bodf` cells at infinity. The same regeneration on
# macOS/aarch64 had matched the goldens exactly, which is the same coin landing
# the same way twice rather than evidence of determinism.
#
# So the entry says what to compare rather than what to skip: anything not listed
# is not a target on this network and never was. The tolerance is its own, taken
# from the 2e-8 the generator measured, because the shared 1e-9 is tighter than
# this network reproduces even when nothing has changed.
NOT_REPRODUCIBLE = {
    "scigrid-de": {
        "compare": ("optimize.objective", "optimize.bus_marginal_price"),
        "relative": 1e-7,
        "why": (
            "one vertex of a degenerate optimal face: PyPSA's Kirchhoff basis differs "
            "between runs, so dispatch, pf and bodf move while the objective holds to "
            "2e-8 (see DEGENERATE_DISPATCH in generate_goldens.py)"
        ),
    },
    # Three more, for a different cause: the solver build rather than PyPSA. highspy
    # 1.16.0 (drift job of 23 Nov 2026) returns another vertex of the optimal face on
    # these, and reported 338 differences across them with every objective unchanged
    # to 3e-16 -- reproduced locally on PyPSA 1.4.0 by moving highspy alone from
    # 1.15.1, numpy at either 2.5.4 or 2.5.5 making no difference.
    #
    # Each golden's own `determinacy` block had already measured these as faces, and
    # it named the moved series exactly: ac-dc-co2's four, ac-dc-txvolume's prices
    # alone, storage-cyclic-co2's branch and storage series. So the lists below keep
    # every series it calls determined, which highspy 1.16 also left alone, and drop
    # `statistics` whole: 27 of its entries moved that the probe's two solves had
    # happened to agree on, two vertices being a sample of a face and not a survey.
    # `lpf`, `pf` and `bodf` do not involve the solver and are compared in full.
    "ac-dc-co2": {
        "compare": ("optimize.objective", "optimize.nominal_opt", "lpf", "pf", "bodf"),
        "relative": DEFAULT_RELATIVE,
        "why": (
            "one vertex of a degenerate optimal face, which highspy 1.16 picks differently: "
            "prices, dispatch and the statistics on them move, the objective holds to 3e-16"
        ),
    },
    "ac-dc-txvolume": {
        "compare": (
            "optimize.objective", "optimize.nominal_opt", "optimize.generator_p",
            "optimize.line_p0", "optimize.link_p0", "lpf", "pf", "bodf",
        ),
        "relative": DEFAULT_RELATIVE,
        "why": (
            "its prices are a face, and highspy 1.16 picks another point on it; dispatch is "
            "determined and still compared, the objective holds to 2e-16"
        ),
    },
    "storage-cyclic-co2": {
        "compare": (
            "optimize.objective", "optimize.nominal_opt", "optimize.bus_marginal_price",
            "optimize.generator_p", "optimize.storage_p_dispatch", "optimize.storage_spill",
            "lpf", "pf", "bodf",
        ),
        "relative": DEFAULT_RELATIVE,
        "why": (
            "branch flows and storage cycling are a face, and highspy 1.16 picks another "
            "point on it; prices and generation are determined and still compared"
        ),
    },
}

# Top-level blocks that describe the GENERATING ENVIRONMENT rather than an answer.
#
# `determinacy` is the one. `generate_goldens.py` solves every network twice -- simplex, then
# interior point with crossover and presolve off -- and records which metric groups the two
# solves disagree about, so `StatsSuite` can skip comparing a metric over an optimal face.
# Useful, and not an answer: whether a given group lands on a face is a property of the
# solver build and the platform, not of PyPSA's model.
#
# Measured, and the measurement is why this exists. The first drift run after the 1.4.0 pin
# reported 114 differences across `ac-dc-co2`, `ac-dc-txcost`, `storage-cyclic-co2` and
# `storage-hvdc` -- exactly the networks the block marks degenerate, minus `scigrid-de` which
# `NOT_REPRODUCIBLE` already covers -- and EVERY reported difference was inside this block.
# Nothing in `optimize` or `statistics` had moved. The goldens were generated on
# macOS/aarch64 with Python 3.14 and the runner is Linux/x86_64 with 3.13, and the two
# disagree about which groups are a tie-break. Noise in the one tool whose job is to tell
# noise from signal.
#
# That block had already shed two drift-prone fields for the same reason -- a per-series
# `excess` margin and the objective gap between the two solves -- and this is the third and
# last of it: the surviving content is the group MEMBERSHIP, which cannot be made
# platform-independent because it is a statement about the solver.
#
# Nothing is left unguarded by skipping it. `StatsSuite` pins the block's content directly --
# "the determinacy measurement finds the five networks it should", and the branch-only claim
# for three of them -- and those cases read the committed goldens, so they hold on whatever
# platform runs the suite. A verdict flipping is a test failure there, which is the right
# place for it: it is not news about upstream.
NOT_COMPARED = ("determinacy",)


def undetermined_prefixes(name: str, body: dict) -> tuple[str, ...]:
    """Result paths the goldens themselves measured as sitting on an optimal face.

    `generate_goldens.py` solves every network twice -- simplex, then interior point
    with crossover and presolve off -- and writes which series and which individual
    statistic keys the two solves disagree about. That measurement is already
    committed, per network, in the `determinacy` block.

    It was being thrown away here. `NOT_COMPARED` drops the block so it cannot
    itself be reported as an upstream change, and nothing then consulted it -- so a
    value this repository had already established is a tie-break got compared anyway
    and reported as drift. That is how the 2026-11-30 run produced 338 differences
    across `ac-dc-co2`, `ac-dc-txvolume` and `storage-cyclic-co2` with pinned and
    latest BOTH at pypsa 1.4.0: not one of them could have been an upstream change,
    because there was no upstream change to make.

    Only the degenerate coordinates are dropped, never a whole block:
    `optimize.objective` is not a series and never appears here, so the one number
    that is invariant across a degenerate face is still compared at full tolerance.
    """
    determinacy = body.get("determinacy")
    if not isinstance(determinacy, dict):
        return ()

    prefixes: list[str] = []

    series = determinacy.get("series")
    if isinstance(series, dict):
        for key, verdict in series.items():
            if isinstance(verdict, dict) and not verdict.get("determined", True):
                prefixes.append(f"{name}.optimize.{key}")

    # Metric FAMILY granularity -- `prices`, not `prices|name` and not one key of it.
    # Both narrower readings were tried against the 2026-11-30 run and both leaked:
    #
    #   per key    44 of 45 paths, leaving `capacity_factor|bus.Line|Manchester` --
    #              a key the probe had not listed although it listed seven others in
    #              the SAME metric.
    #   per metric 334 of 338, leaving `prices|{bus_carrier,carrier,location,unit}`
    #              on `storage-cyclic-co2` -- where the probe HAD flagged
    #              `prices|name` as undetermined, by up to 0.77 on a single bus.
    #
    # The groupings of one metric are the same numbers aggregated differently, so a
    # quantity that is a tie-break per bus is a tie-break per carrier too; averaging
    # merely cancels most of it (those four moved by 0.001 on 128). Degeneracy is a
    # property of the quantity, not of how it is grouped -- and which grouping a
    # probe happens to catch is platform-dependent, which is the whole point of
    # NOT_COMPARED. So the family is the unit.
    #
    # A family with nothing undetermined anywhere is still compared in full.
    statistics = determinacy.get("statistics")
    if isinstance(statistics, dict):
        # Emitted as the family itself, not as the groupings present in the block.
        # The four that leaked are not KEYS of it: `storage-cyclic-co2` records
        # `prices|bus`, `prices|country` and `prices|name` and nothing else, so
        # enumerating what the probe wrote could never have reached
        # `prices|bus_carrier`. The prefix has to stand for every grouping of the
        # family, including the ones the probe did not record.
        for metric, verdict in statistics.items():
            if isinstance(verdict, dict) and verdict.get("undetermined"):
                prefixes.append(f"{name}.statistics.{metric.split('|', 1)[0]}")

    return tuple(prefixes)


def is_undetermined(path: str, prefixes: tuple[str, ...]) -> bool:
    """Whether `path` names a cell under one of `prefixes`.

    Matched on a boundary rather than a bare `startswith`, so a frame called
    `line_p0` does not also swallow a hypothetical `line_p0_margin`. `|` is a
    boundary too, because a statistics prefix names a metric FAMILY and has to
    match every grouping of it: `prices` covers `prices|carrier`, and must not
    cover a hypothetical `prices_spread`.
    """
    return any(
        path == prefix
        or path.startswith(prefix + "[")
        or path.startswith(prefix + ".")
        or path.startswith(prefix + "|")
        for prefix in prefixes
    )

# Enough to see the shape of a drift without pasting a 852-bus frame into a job
# summary. The count of what was withheld is always printed -- a silent truncation
# reads as "that was all of it".
MAX_REPORTED = 40


class Drift:
    """One difference, with enough context to find it again."""

    def __init__(self, path: str, kind: str, old, new, relative: float | None = None) -> None:
        self.path = path
        self.kind = kind
        self.old = old
        self.new = new
        self.relative = relative

    def __str__(self) -> str:
        if self.kind == "structural":
            return f"{self.path}: {self.old} -> {self.new}"
        if self.relative is None:
            return f"{self.path}: {self.old!r} -> {self.new!r}"
        return f"{self.path}: {self.old!r} -> {self.new!r}  (relative {self.relative:.3e})"


def relative_change(old: float, new: float) -> float:
    """Change scaled so a value near zero does not make the ratio meaningless.

    The same scaling `ValidationLadder.relativeGap` uses on the Scala side, and
    for the same reason: dividing by an objective that is legitimately 0.0 gives
    infinity for a difference of 1e-18.
    """
    return abs(new - old) / max(1.0, abs(old))


def compare_number(path: str, old, new, rel_tol: float, abs_tol: float) -> list[Drift]:
    # NaN is a value here rather than an error: `lpf` records NaN by construction
    # for a link flow it does not determine, and two NaNs agreeing is agreement.
    old_nan = isinstance(old, float) and math.isnan(old)
    new_nan = isinstance(new, float) and math.isnan(new)
    if old_nan or new_nan:
        if old_nan and new_nan:
            return []
        return [Drift(path, "numeric", old, new)]

    if old == new:
        return []
    if abs(new - old) <= abs_tol:
        return []
    rel = relative_change(float(old), float(new))
    if rel <= rel_tol:
        return []
    return [Drift(path, "numeric", old, new, rel)]


def compare_frame(path: str, old: dict, new: dict, rel_tol: float, abs_tol: float) -> list[Drift]:
    """Compare a `{columns, values}` frame cell by cell.

    Columns are compared as a list rather than a set: order is what the row
    tuples are indexed by, so a reordering is a structural change even though
    every name survives.
    """
    if old["columns"] != new["columns"]:
        return [Drift(f"{path}.columns", "structural", old["columns"], new["columns"])]
    if len(old["values"]) != len(new["values"]):
        return [Drift(
            f"{path}.values", "structural",
            f"{len(old['values'])} rows", f"{len(new['values'])} rows",
        )]

    out: list[Drift] = []
    columns = old["columns"]
    for r, (old_row, new_row) in enumerate(zip(old["values"], new["values"])):
        if len(old_row) != len(new_row):
            out.append(Drift(
                f"{path}.values[{r}]", "structural",
                f"{len(old_row)} cells", f"{len(new_row)} cells",
            ))
            continue
        for c, (a, b) in enumerate(zip(old_row, new_row)):
            name = columns[c] if c < len(columns) else c
            out.extend(compare_value(f"{path}[{r}][{name}]", a, b, rel_tol, abs_tol))
    return out


def is_frame(value) -> bool:
    return isinstance(value, dict) and {"columns", "values"} <= set(value)


def tagged_nan(value):
    """`generate_goldens.py` writes NaN as `{"$nan": true}`, which JSON can hold."""
    if isinstance(value, dict) and set(value) == {"$nan"}:
        return math.nan
    return value


def compare_value(path: str, old, new, rel_tol: float, abs_tol: float) -> list[Drift]:
    old = tagged_nan(old)
    new = tagged_nan(new)

    if is_frame(old) != is_frame(new):
        return [Drift(path, "structural", type_name(old), type_name(new))]
    if is_frame(old):
        return compare_frame(path, old, new, rel_tol, abs_tol)

    if isinstance(old, dict) and isinstance(new, dict):
        out: list[Drift] = []
        for key in sorted(set(old) | set(new)):
            if key not in old:
                out.append(Drift(f"{path}.{key}", "structural", "absent", "present"))
            elif key not in new:
                out.append(Drift(f"{path}.{key}", "structural", "present", "absent"))
            else:
                out.extend(compare_value(f"{path}.{key}", old[key], new[key], rel_tol, abs_tol))
        return out

    if isinstance(old, list) and isinstance(new, list):
        if len(old) != len(new):
            return [Drift(path, "structural", f"{len(old)} items", f"{len(new)} items")]
        out = []
        for i, (a, b) in enumerate(zip(old, new)):
            out.extend(compare_value(f"{path}[{i}]", a, b, rel_tol, abs_tol))
        return out

    # bool before number: `True == 1` in Python, so a `converged` flag flipping
    # to 1.0 would otherwise compare equal and pass as no change.
    if isinstance(old, bool) or isinstance(new, bool):
        return [] if old is new else [Drift(path, "categorical", old, new)]

    if isinstance(old, (int, float)) and isinstance(new, (int, float)):
        return compare_number(path, old, new, rel_tol, abs_tol)

    if old != new:
        return [Drift(path, "categorical", old, new)]
    return []


def type_name(value) -> str:
    if is_frame(value):
        return "frame"
    return type(value).__name__


def load(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def compare_directories(old_dir: Path, new_dir: Path, rel_tol: float, abs_tol: float):
    """Compare every `<network>.json` present in both, and name those that are not.

    A network missing from the new side is reported rather than skipped. Upstream
    dropping an example network is exactly the kind of thing that should reach a
    human, and a comparison that quietly iterated over the intersection would
    report "no drift" for a directory that had lost half its contents.
    """
    old_names = {p.stem for p in old_dir.glob("*.json")}
    new_names = {p.stem for p in new_dir.glob("*.json")}

    missing = sorted(old_names - new_names)
    added = sorted(new_names - old_names)

    drifts: list[Drift] = []
    # name -> how many differences its own determinacy measurement accounted for.
    suppressed: dict[str, int] = {}
    for name in sorted(old_names & new_names):
        old_body = load(old_dir / f"{name}.json")
        new_body = load(new_dir / f"{name}.json")
        # Read from the PINNED side and before `NOT_COMPARED` strips the block.
        undetermined = undetermined_prefixes(name, old_body)
        # Dropped from both sides before anything is compared, so a block that describes
        # the generating environment cannot be reported as an upstream change. See
        # `NOT_COMPARED`.
        old_body = {k: v for k, v in old_body.items() if k not in NOT_COMPARED}
        new_body = {k: v for k, v in new_body.items() if k not in NOT_COMPARED}

        policy = NOT_REPRODUCIBLE.get(name)
        if policy is None:
            found = compare_value(name, old_body, new_body, rel_tol, abs_tol)
            kept = [d for d in found if not is_undetermined(str(d.path), undetermined)]
            if len(kept) != len(found):
                suppressed[name] = len(found) - len(kept)
            drifts.extend(kept)
            continue
        # Only the named paths, at this network's own tolerance. Comparing the
        # rest would report a difference that is true, meaningless and 67,000
        # lines long, which is the same as reporting nothing.
        for path in policy["compare"]:
            old_at, new_at = old_body, new_body
            for step in path.split("."):
                old_at = old_at.get(step) if isinstance(old_at, dict) else None
                new_at = new_at.get(step) if isinstance(new_at, dict) else None
            if old_at is None or new_at is None:
                drifts.append(Drift(
                    f"{name}.{path}", "structural",
                    "present" if old_at is not None else "absent",
                    "present" if new_at is not None else "absent",
                ))
                continue
            drifts.extend(compare_value(
                f"{name}.{path}", old_at, new_at, policy["relative"], abs_tol,
            ))
    return drifts, missing, added, sorted(old_names & new_names), suppressed


def report(drifts, missing, added, compared, rel_tol, out, err, suppressed=None) -> int:
    limited = [n for n in compared if n in NOT_REPRODUCIBLE]
    if not drifts and not missing and not added:
        print(
            f"{len(compared)} networks compared at relative tolerance {rel_tol:.0e}: "
            "every result is unchanged",
            file=out,
        )
        for name in limited:
            # Never silently: a clean run that quietly skipped most of the
            # largest network reads as coverage it does not have.
            policy = NOT_REPRODUCIBLE[name]
            print(
                f"  {name}: only {', '.join(policy['compare'])} at {policy['relative']:.0e} "
                f"-- {policy['why']}",
                file=out,
            )
        for name, count in sorted((suppressed or {}).items()):
            # Same rule as above: never silently. A green run that set aside 338
            # cells has to say so, or it reads as coverage it does not have.
            print(
                f"  {name}: {count} difference(s) on coordinates this network's own "
                "determinacy measurement marks undetermined",
                file=out,
            )
        return 0

    print("## Results drift", file=out)
    print(file=out)

    for name in missing:
        print(f"- **{name}** is missing from the new results entirely", file=out)
    for name in added:
        print(f"- **{name}** is new and has no pinned result to compare", file=out)
    if missing or added:
        print(file=out)

    by_kind = {"structural": [], "categorical": [], "numeric": []}
    for drift in drifts:
        by_kind[drift.kind].append(drift)

    for kind, heading in (
        ("structural", "Structural — upstream changed the shape of a result"),
        ("categorical", "Categorical — a status or flag changed"),
        # Not "more than {rel_tol}": a network in NOT_REPRODUCIBLE is compared at
        # its own, looser tolerance, and naming one figure for all of them would
        # be the kind of tidy sentence that is not true of every row under it.
        ("numeric", "Numeric — moved by more than the tolerance for that network"),
    ):
        found = by_kind[kind]
        if not found:
            continue
        print(f"### {heading} ({len(found)})", file=out)
        print(file=out)
        for drift in found[:MAX_REPORTED]:
            print(f"- `{drift}`", file=out)
        if len(found) > MAX_REPORTED:
            print(f"- …and {len(found) - MAX_REPORTED} more not listed", file=out)
        print(file=out)

    limited = [n for n in compared if n in NOT_REPRODUCIBLE]
    if limited:
        print("### Compared in part", file=out)
        print(file=out)
        for name in limited:
            policy = NOT_REPRODUCIBLE[name]
            print(
                f"- `{name}`: only {', '.join(policy['compare'])} at "
                f"{policy['relative']:.0e} — {policy['why']}",
                file=out,
            )
        print(file=out)

    if suppressed:
        print("### Accounted for by the goldens' own determinacy measurement", file=out)
        print(file=out)
        for name, count in sorted(suppressed.items()):
            print(
                f"- `{name}`: {count} difference(s) on coordinates the pinned goldens "
                "record as undetermined (an optimal face, not an upstream change)",
                file=out,
            )
        print(file=out)

    networks = sorted({str(d.path).split(".")[0] for d in drifts})
    print(f"{len(drifts)} differences across {len(networks)} networks: {', '.join(networks)}", file=err)
    return 1


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("usage: results_drift.py OLD_RESULTS_DIR NEW_RESULTS_DIR", file=sys.stderr)
        return 2
    old_dir, new_dir = Path(argv[0]), Path(argv[1])
    for directory in (old_dir, new_dir):
        if not directory.is_dir():
            print(f"not a directory: {directory}", file=sys.stderr)
            return 2

    drifts, missing, added, compared, suppressed = compare_directories(
        old_dir, new_dir, DEFAULT_RELATIVE, DEFAULT_ABSOLUTE
    )
    if not compared and not missing and not added:
        print(f"no result files in {old_dir} or {new_dir}", file=sys.stderr)
        return 2
    return report(
        drifts, missing, added, compared, DEFAULT_RELATIVE, sys.stdout, sys.stderr, suppressed
    )


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
