#!/usr/bin/env python3
"""Prima against HiGHS on every golden network, perturbed into scenarios the goldens never saw.

`test_prima_solver.py` compares Prima with the answers HiGHS recorded for each network as
built. This asks the same question off those points: each network is rebuilt, pushed into a
scenario -- more load, less load, congested branches, scarce renewables, jittered costs, a load
no fleet can serve -- and solved twice, by HiGHS through `n.optimize` and by Prima through
`prima_lp.linopy.optimize`. Nothing is recorded; both answers come from the same run.

What has to hold, for every network and scenario:

- **The outcome.** Both optimal, or both infeasible. HiGHS's and Prima's "infeasible or
  unbounded" match either side.
- **The objective**, to 1e-7 relative (1e-6 on a mixed-integer network, solved to a 1e-6 gap).
- **A certificate of Prima's answer**, computed here from linopy's own matrices and the point
  and duals Prima assigned: the primal residual, the dual residual (row-dual signs, and
  reduced costs against the bounds they price), and the gap between primal and dual
  objectives, each to 1e-6 of its scale. A feasible point whose objective meets a feasible
  dual's is optimal, whatever HiGHS says -- so this does not depend on the two solvers
  breaking ties the same way, which on a perturbed network nothing has recorded. HiGHS's
  answer is held to the same certificate, so a wrong certificate shows up as a HiGHS failure.
  A mixed-integer network has no duals: its point is checked for feasibility and integrality.

Where they are known not to agree, `KNOWN` says why, strictly: a known failure that passes
fails the run.

Dispatch is also compared, as information, in the `costs-jitter` scenario: jittering every
marginal cost breaks the ties that make dispatch a face, so the two usually agree there, but
storage and fixed capacities can still leave a face, so it is reported and not asserted.

Needs what `test_prima_solver.py` needs. `scigrid-de` is left out unless named, being about
two minutes a solve:

    ./reference/.venv/bin/python reference/test_prima_scenarios.py [network ...]
"""

from __future__ import annotations

import contextlib
import io
import logging
import sys
import time
import warnings
import zlib
from collections.abc import Callable
from pathlib import Path

import numpy as np
import pandas as pd
import scipy.sparse as sp

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import generate_goldens as goldens  # noqa: E402
from prima_lp.linopy import optimize  # noqa: E402

OBJECTIVE = 1e-7
OBJECTIVE_MIP = 1e-6
CERTIFICATE = 1e-6

#: Networks too large to solve to 1e-8 inside a run, as (Prima's tolerance, objective,
#: certificate). Left out of the default run and named to run them; CI does that weekly
#: (`.github/workflows/prima-scigrid.yml`).
#:
#: `scigrid-de` -- 60,552 columns -- is solved to 1e-6, about a minute and a half a solve. At
#: that tolerance its objectives agree with HiGHS to under 1e-6 (2.6e-7 to 7.4e-7 measured
#: across the seven scenarios) and its certificate comes in at a few 1e-6 (primal 1.5e-6, dual
#: 4.2e-6 on `base`), so both limits move with the tolerance, as `test_prima_solver.py`'s do.
LOOSE = {"scigrid-de": (1e-6, 1e-6, 1e-5)}
SLOW = set(LOOSE)

INFEASIBLE = {"infeasible", "infeasible_or_unbounded"}

#: Scenarios where Prima is known to disagree, as {(network, scenario): fragment}, where the
#: fragment has to occur in one of the problems `check` reports -- for a problem reported as
#: "HiGHS infeasible, Prima iteration_limit", the fragment "Prima iteration_limit". A
#: description in other words never matches, and the run reports the scenario as failing.
#: Strict: one that starts to agree fails the run, so the entry is removed once the cause is
#: fixed. Prima 0.2.0's fix for oluies/prima#27 -- presolve hid infeasibility on four
#: hundredfold-load networks -- emptied it once.
#:
#: `scigrid-de` with scarce renewables: Prima reports optimal and its objective agrees, but the
#: duals presolve restores fail the certificate by 2.3e-3. One pumped-hydro unit's dispatch
#: sits 3e-4 MW above its zero bound -- on it, at a 1e-6 solve -- and presolve prices that
#: bound's row only within an absolute 1e-7, so its dual comes back 0 (oluies/prima#80).
#: Without presolve the same solve's dual residual is 1e-5.
KNOWN: dict[tuple[str, str], str] = {
    ("scigrid-de", "renewables-scarce"): "Prima dual",
}


# --- Scenarios -------------------------------------------------------------------------------


def _scale(df: pd.DataFrame, column: str, factor, rows=None) -> None:
    if column in df and len(df):
        rows = df.index if rows is None else rows
        df.loc[rows, column] = df.loc[rows, column] * factor


def _scale_series(frame: pd.DataFrame, factor) -> None:
    if not frame.empty:
        frame.loc[:, :] = frame.to_numpy() * factor


def scale_load(factor: float) -> Callable:
    def apply(n, rng) -> None:
        _scale(n.loads, "p_set", factor)
        _scale_series(n.loads_t.p_set, factor)

    return apply


def congested(n, rng) -> None:
    """Half the capacity of every branch that is not being sized."""
    for df, nom, ext in [
        (n.lines, "s_nom", "s_nom_extendable"),
        (n.transformers, "s_nom", "s_nom_extendable"),
        (n.links, "p_nom", "p_nom_extendable"),
    ]:
        if len(df):
            _scale(df, nom, 0.5, df.index[~df[ext].astype(bool)])


def scarce_renewables(n, rng) -> None:
    """Every time-varying availability halved."""
    _scale_series(n.generators_t.p_max_pu, 0.5)
    _scale_series(n.storage_units_t.inflow, 0.5)


def costs_jitter(n, rng) -> None:
    """Every marginal cost moved by up to 20%, plus a small distinct offset, so no two tie."""
    for df, frame in [
        (n.generators, n.generators_t.marginal_cost),
        (n.links, n.links_t.marginal_cost),
        (n.storage_units, n.storage_units_t.marginal_cost),
        (n.stores, n.stores_t.marginal_cost),
    ]:
        if len(df) and "marginal_cost" in df:
            k = len(df)
            df["marginal_cost"] = df["marginal_cost"] * rng.uniform(0.8, 1.2, k) + rng.uniform(
                0.01, 0.1, k
            )
        if not frame.empty:
            _scale_series(frame, rng.uniform(0.8, 1.2, frame.shape))


def extreme_load(n, rng) -> None:
    """A hundred times the load: infeasible unless something can be built to meet it."""
    scale_load(100.0)(n, rng)


SCENARIOS: dict[str, Callable] = {
    "base": lambda n, rng: None,
    "load-high": scale_load(1.3),
    "load-low": scale_load(0.6),
    "congested": congested,
    "renewables-scarce": scarce_renewables,
    "costs-jitter": costs_jitter,
    "load-extreme": extreme_load,
}


def build(name: str, scenario: str):
    # Seeded per network and scenario, so HiGHS and Prima see the same perturbation.
    rng = np.random.default_rng(zlib.crc32(f"{name}/{scenario}".encode()))
    n = goldens.NETWORKS[name]()
    SCENARIOS[scenario](n, rng)
    return n


# --- Certificate -----------------------------------------------------------------------------


def certificate(model, move: Callable | None = None) -> dict[str, float]:
    """Primal residual, dual residual and duality gap of the solution assigned to `model`,
    each relative to its scale. Mixed-integer: primal residual and integrality only."""
    m = model.matrices
    a = sp.csr_array(m.A) if m.A is not None else sp.csr_array((0, len(m.c)))
    b, c = np.asarray(m.b, float), np.asarray(m.c, float)
    lb, ub = np.asarray(m.lb, float), np.asarray(m.ub, float)
    sense = np.asarray(m.sense)
    x = np.asarray(m.sol, float)
    if move is not None:
        x = move(x)
    if np.isnan(x).any():
        return {"primal": np.inf}

    ax = a @ x
    row = np.where(
        sense == "<",
        np.maximum(ax - b, 0),
        np.where(sense == ">", np.maximum(b - ax, 0), np.abs(ax - b)),
    )
    col = np.maximum(lb - x, 0) + np.maximum(x - ub, 0)
    bscale = max(1.0, float(np.max(np.abs(b), initial=0)), float(np.max(np.abs(x), initial=0)))
    out = {"primal": float(max(row.max(initial=0), col.max(initial=0))) / bscale}

    vtypes = np.asarray(m.vtypes) if m.vtypes is not None else np.array([])
    integer = np.isin(vtypes, ["I", "B"])
    if integer.any():
        out["integrality"] = float(np.max(np.abs(x[integer] - np.round(x[integer]))))
        return out

    # Everything as a minimisation: linopy's duals are d(objective)/d(rhs) in the model's sense.
    flip = -1.0 if model.objective.sense == "max" else 1.0
    c = flip * c
    y = flip * np.asarray(m.dual, float)
    if np.isnan(y).any():
        out["dual"] = np.inf
        return out
    sign = np.where(sense == "<", np.maximum(y, 0), np.where(sense == ">", np.maximum(-y, 0), 0))
    r = c - a.T @ y
    has_lb, has_ub = np.isfinite(lb), np.isfinite(ub)
    # A reduced cost is priced by the bound on the side it pushes against; with no bound there,
    # it has to be zero.
    rc = np.where(has_lb, 0, np.maximum(r, 0)) + np.where(has_ub, 0, np.maximum(-r, 0))
    cscale = max(1.0, float(np.max(np.abs(c), initial=0)), float(np.max(np.abs(y), initial=0)))
    out["dual"] = float(max(sign.max(initial=0), rc.max(initial=0))) / cscale

    primal = float(c @ x)
    dual = float(
        b @ y
        + np.sum(np.where(has_lb, lb, 0) * np.maximum(r, 0))
        + np.sum(np.where(has_ub, ub, 0) * np.minimum(r, 0))
    )
    out["gap"] = abs(primal - dual) / max(1.0, abs(primal))
    return out


def failing(cert: dict[str, float], limit: float = CERTIFICATE) -> list[str]:
    limits = {"primal": limit, "dual": limit, "gap": limit, "integrality": 1e-6}
    return [f"{k} {v:.1e}" for k, v in cert.items() if not v <= limits[k]]


# --- Solving ---------------------------------------------------------------------------------


def solve_highs(name: str, scenario: str):
    n = build(name, scenario)
    with contextlib.redirect_stdout(io.StringIO()):
        status, condition = n.optimize(
            solver_name="highs",
            multi_investment_periods=name in goldens.MULTI_INVEST,
            solver_options={"mip_rel_gap": 1e-9, "output_flag": False},
        )
    return n, status, condition


def solve_prima(name: str, scenario: str):
    n = build(name, scenario)
    tol = LOOSE[name][0] if name in LOOSE else 1e-8
    with contextlib.redirect_stdout(io.StringIO()):
        status, condition = optimize(
            n,
            multi_investment_periods=name in goldens.MULTI_INVEST,
            solver_options={"tol": tol, "max_iterations": 1_000_000},
        )
    return n, status, condition


def dispatch_difference(h, p) -> float | None:
    want, got = h.generators_t.p, p.generators_t.p
    if want.empty:
        return None
    scale = max(1.0, float(np.nanmax(np.abs(want.to_numpy()))))
    return float(np.nanmax(np.abs(got.reindex_like(want).to_numpy() - want.to_numpy()))) / scale


def check(name: str, scenario: str) -> tuple[list[str], str]:
    """What disagrees, empty if nothing does, and a note on what was found."""
    h, hs, hc = solve_highs(name, scenario)
    p, ps, pc = solve_prima(name, scenario)

    if hc in INFEASIBLE or pc in INFEASIBLE:
        agree = hc == pc or (
            hc in INFEASIBLE and pc in INFEASIBLE and "infeasible_or_unbounded" in (hc, pc)
        )
        return ([] if agree else [f"HiGHS {hc}, Prima {pc}"]), f"both {pc}" if agree else ""
    if hc != "optimal":
        return [f"HiGHS did not solve: {hs}/{hc}"], ""
    if pc != "optimal":
        return [f"Prima did not solve: {ps}/{pc}"], ""

    integer = bool(h.generators.get("committable", pd.Series(dtype=bool)).any())
    _, objective_tol, certificate_tol = LOOSE.get(name, (None, OBJECTIVE, CERTIFICATE))
    problems = []
    rel = abs(p.objective - h.objective) / max(1.0, abs(h.objective))
    if not rel <= (max(OBJECTIVE_MIP, objective_tol) if integer else objective_tol):
        problems.append(f"objective {p.objective} against {h.objective} (rel {rel:.1e})")
    problems += [f"Prima {f}" for f in failing(certificate(p.model), certificate_tol)]
    problems += [f"HiGHS {f}" for f in failing(certificate(h.model), certificate_tol)]

    note = f"obj {rel:.0e}"
    if scenario == "costs-jitter":
        d = dispatch_difference(h, p)
        if d is not None:
            note += f", dispatch {d:.0e}"
    return problems, note


def main(names: list[str], scenarios: list[str]) -> int:
    failures = total = 0
    for name in names:
        for scenario in scenarios:
            start = time.perf_counter()
            try:
                problems, note = check(name, scenario)
            except Exception as e:  # a builder or a perturbation that does not apply
                problems, note = [f"{type(e).__name__}: {e}"], ""
            took = time.perf_counter() - start
            known = KNOWN.get((name, scenario))
            if known is not None:
                expected = any(known in p for p in problems)
                label = "known" if expected else "FAIL"
                problems = [] if expected else [f"known to fail ({known}), and did not"] + problems
            else:
                label = "FAIL" if problems else "ok"
            print(
                f"{label:5} {name:30} {scenario:18} {took:6.1f}s  {'; '.join(problems) or note}",
                flush=True,
            )
            failures += bool(problems)
            total += 1
    print(f"\n{total - failures} of {total} network scenarios agree with HiGHS or fail as known")
    return failures


def test_the_certificate_can_fail() -> None:
    """Move a solved point off its optimum and the certificate has to notice."""
    n, _, condition = solve_prima("ac-dc-meshed", "base")
    assert condition == "optimal"
    assert not failing(certificate(n.model))
    assert failing(certificate(n.model, move=lambda x: x * 1.01))
    assert failing(certificate(n.model, move=lambda x: x - 1.0))


if __name__ == "__main__":
    warnings.filterwarnings("ignore")
    logging.disable(logging.WARNING)
    args = sys.argv[1:]
    names = [a for a in args if a in goldens.NETWORKS] or [
        k for k in goldens.NETWORKS if k not in SLOW
    ]
    scenarios = [a for a in args if a in SCENARIOS] or list(SCENARIOS)
    test_the_certificate_can_fail()
    print("the certificate notices a point moved off its optimum")
    sys.exit(1 if main(names, scenarios) else 0)
