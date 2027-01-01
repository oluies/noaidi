#!/usr/bin/env python3
"""Prima in place of HiGHS, on every golden network, against the answers HiGHS recorded.

PyPSA does not solve anything itself: it builds a linopy model and hands it to a solver.
`prima_lp.linopy.optimize` hands it to Prima instead and writes the answer back through
linopy, so PyPSA's own post-processing -- dispatch, flows, nodal prices -- runs on Prima's
result exactly as it runs on HiGHS's. This builds each network with the generator's own
builder, solves it that way, and compares with `goldens/results`.

What is compared, and why not everything:

- **The objective**, always, to 1e-7 relative -- 1e-6 on `scigrid-de`, solved at 1e-6 to fit
  in a test run (see `LOOSE`). An LP's optimal value is unique even where nothing else is.
- **Dispatch and flows** (`generator_p`, `line_p0`, `transformer_p0`, `link_p0`), where the
  golden's determinacy record says they are determined. Where it says they are not, two
  correct solvers may return different points of the same optimal face, and comparing them
  would measure tie-breaking.
- **Nodal prices**, likewise -- except on a mixed-integer network, where branch-and-bound
  reports no duals (HiGHS's come from re-solving the LP with the integers fixed), and on the
  networks in `DUAL_FACES`, which the determinacy probe calls determined and are not.

Each solve has to end `optimal`. linopy reports a time-limited solve as status "ok" too, so
the condition is checked, not the status.

Needs PyPSA (the pinned version) and `prima-lp[pypsa]`: prima-lp at `primaVersion` in
build.sbt, highspy and linopy as `.github/workflows/ci.yml` pins them. With no version, an
older venv keeps whatever prima-lp it already has.

    uv venv reference/.venv --python 3.14
    uv pip install --python reference/.venv/bin/python "pypsa==1.4.0" "highspy==1.16.1" \
        "linopy==0.10.1" "prima-lp[pypsa]==0.7.1"
    ./reference/.venv/bin/python reference/test_prima_solver.py [network ...]

Plain asserts and a `__main__`, matching the other checkers here.
"""

from __future__ import annotations

import contextlib
import io
import json
import logging
import sys
import time
import warnings
from pathlib import Path

import numpy as np
import pandas as pd

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import generate_goldens as goldens  # noqa: E402
from prima_lp.linopy import optimize  # noqa: E402

RESULTS = HERE / "goldens" / "results"

#: Prima's tolerance, and the objective agreement asked of it.
TOLERANCE = 1e-8
OBJECTIVE = 1e-7
#: Dispatch, flows and prices, relative to the largest magnitude in each frame.
SERIES = 1e-5

#: Networks too large to solve to 1e-8 inside a test run, as (tolerance, objective, series).
#: `scigrid-de` -- 142,968 rows and 240,466 nonzeros -- takes about 110 s to 1e-6 and does not
#: finish 1e-8 in 180 s. Its prices land 4.3e-4 of their scale from HiGHS's there: a
#: first-order method's duals are looser than its objective at the same tolerance, and this
#: is the tolerance, not a disagreement, which is why the series bound moves with it.
LOOSE = {"scigrid-de": (1e-6, 1e-6, 1e-3)}

#: Prices the determinacy probe records as determined, which are not.
#:
#: `annuitised-capital`: one constraint ties the four snapshots' prices together and fixes
#: only their sum. HiGHS returns a vertex of that face -- [11.2, 11.2114, 11.2, 11.2] -- and
#: Prima, an interior-type method, its centre: 11.202854 in every snapshot, the same at 1e-8,
#: 1e-10 and 1e-12, presolve on or off. The probe solved twice with HiGHS and landed on the
#: same vertex both times, which is why it calls the prices determined. What is unique, the
#: sum over snapshots at each bus, is what is compared instead.
DUAL_FACES = {"annuitised-capital": "snapshot sum"}

#: Frames compared, with the determinacy key each is checked against.
FRAMES = {
    "generator_p": lambda n: n.generators_t.p,
    "line_p0": lambda n: n.lines_t.p0,
    "transformer_p0": lambda n: n.transformers_t.p0,
    "link_p0": lambda n: n.links_t.p0,
    "bus_marginal_price": lambda n: n.buses_t.marginal_price,
}


def golden(name: str) -> dict:
    return json.loads((RESULTS / f"{name}.json").read_text())


def frame(j: dict | None) -> pd.DataFrame | None:
    """A recorded frame, its rows by position: a multi-period network's snapshots are
    (period, step) pairs, and PyPSA hands its own frame back in the same order."""
    if not j or not j.get("columns"):
        return None
    return pd.DataFrame(j["values"], columns=j["columns"], dtype=float)


def deviation(ours: pd.DataFrame, want: pd.DataFrame) -> float:
    """Largest difference, relative to the largest magnitude in the recorded frame."""
    got = ours.reindex(columns=want.columns).to_numpy(dtype=float)
    scale = max(1.0, float(np.nanmax(np.abs(want.to_numpy()))))
    return float(np.nanmax(np.abs(got - want.to_numpy()))) / scale


def check(name: str) -> list[str]:
    """Solve `name` with Prima; return what disagrees with HiGHS, empty if nothing does."""
    gold = golden(name)
    opt = gold["optimize"]
    tol, objective_tol, series_tol = LOOSE.get(name, (TOLERANCE, OBJECTIVE, SERIES))
    with contextlib.redirect_stdout(io.StringIO()):
        n = goldens.NETWORKS[name]()
        status, condition = optimize(
            n,
            multi_investment_periods=name in goldens.MULTI_INVEST,
            solver_options={"tol": tol, "max_iterations": 1_000_000},
        )
    if (status, condition) != ("ok", "optimal"):
        return [f"did not solve: {status}/{condition}"]

    problems = []
    rel = abs(n.objective - opt["objective"]) / max(1.0, abs(opt["objective"]))
    if not rel <= objective_tol:
        problems.append(f"objective {n.objective} against {opt['objective']} (rel {rel:.1e})")

    determined = gold.get("determinacy", {}).get("series", {})
    # Committable units, modular capacity and maintenance all make the problem mixed-integer:
    # an extendable asset with a positive `{p,s,e}_nom_mod` (PyPSA's `c.modulars`), or a
    # maintainable one.
    integer = bool(n.generators.get("committable", pd.Series(dtype=bool)).any()) or any(
        not n.c[c].modulars.intersection(n.c[c].extendables).empty
        for c in ("Generator", "Line", "Transformer", "Link", "StorageUnit", "Store")
    ) or any(
        bool(n.c[c].static.get("maintainable", pd.Series(dtype=bool)).any())
        for c in ("Generator", "Link")
    )
    for key, read in FRAMES.items():
        want = frame(opt.get(key))
        if want is None or want.empty:
            continue
        if not determined.get(key, {}).get("determined", True):
            continue  # a face of optima: comparing would measure tie-breaking
        ours = read(n)
        if key == "bus_marginal_price":
            if integer:
                continue  # branch-and-bound reports no duals
            if name in DUAL_FACES:
                ours = ours.reindex(columns=want.columns).sum().to_frame().T
                want = want.sum().to_frame().T
        d = deviation(ours, want)
        if not d <= series_tol:
            problems.append(f"{key} differs by {d:.1e} of its scale")
    return problems


def networks_with_an_optimum() -> list[str]:
    return [
        name
        for name in goldens.NETWORKS
        if "objective" in golden(name).get("optimize", {})
    ]


def test_every_golden_network(names: list[str]) -> int:
    failures = 0
    for name in names:
        start = time.perf_counter()
        problems = check(name)
        took = time.perf_counter() - start
        print(f"{'FAIL' if problems else 'ok  '}  {name:32} {took:6.1f}s  {'; '.join(problems)}")
        failures += bool(problems)
    return failures


def test_the_comparison_can_fail() -> None:
    """A suite that cannot fail proves nothing: perturb a recorded objective and a recorded
    price, and the comparison has to notice both."""
    name = "ac-dc-meshed"
    original = golden

    def perturbed(which: str):
        def fake(n: str) -> dict:
            g = original(n)
            if which == "objective":
                g["optimize"]["objective"] *= 1 + 1e-5
            else:
                g["optimize"]["bus_marginal_price"]["values"][0][0] += 1.0
            return g

        return fake

    module = sys.modules[__name__]
    for which, expect in [("objective", "objective"), ("price", "bus_marginal_price")]:
        module.golden = perturbed(which)
        try:
            problems = check(name)
        finally:
            module.golden = original
        assert any(p.startswith(expect) for p in problems), (which, problems)


if __name__ == "__main__":
    warnings.filterwarnings("ignore")
    logging.disable(logging.WARNING)
    names = sys.argv[1:] or networks_with_an_optimum()
    test_the_comparison_can_fail()
    print("the comparison notices a perturbed objective and a perturbed price")
    failed = test_every_golden_network(names)
    print(f"\n{len(names) - failed} of {len(names)} networks agree with HiGHS")
    sys.exit(1 if failed else 0)
