# PyPSA reference

A pinned PyPSA install and the golden files generated from it. Everything in the
Scala port from L1 upwards is checked against these.

The point is not that PyPSA is authoritative about power systems. It is that the
port has to agree with *this implementation*, including wherever it is
idiosyncratic, or the two are not interchangeable.

`tables` is PyPSA's optional HDF5 dependency. Without it `export_to_hdf5` raises,
so the `.h5` goldens cannot be written — netCDF needs nothing extra, because
xarray's netCDF-4 backend is already a PyPSA dependency.

## Recreating

```bash
uv venv reference/.venv --python 3.14
uv pip install --python reference/.venv/bin/python "pypsa==1.4.0" highspy tables
./reference/.venv/bin/python reference/generate_goldens.py
```

The virtualenv is not committed; the goldens are, so the Scala tests can run
without Python present. Regenerate and commit the diff when the pinned version
is bumped — a change in the goldens *is* the compatibility break, and reviewing
it is the point.

## Noticing that upstream moved

The goldens are pinned, so they cannot drift. Upstream can, and nothing in CI
can see it: CI only ever reads this directory, which will keep reporting the port
correct long after PyPSA has changed underneath it.

`.github/workflows/pypsa-drift.yml` runs weekly, installs the *newest* PyPSA and
compares. It deliberately does not regenerate anything here — a schema from an
unpinned version is not a golden, it is the thing a golden gets compared
against, and a job that quietly rewrote these files would destroy the reviewable
diff that is the whole point of pinning.

```bash
# Just the component registry, from whichever PyPSA is installed.
./reference/.venv/bin/python reference/generate_goldens.py --schema-only /tmp/schema.json

# What changed, and whether any of it can move a number. Stdlib only, so it runs
# on a bare checkout. Exit 1 means drift.
python3 reference/schema_drift.py reference/goldens/schema.json /tmp/schema.json
python3 reference/test_schema_drift.py     # the comparator's own tests
```

A reworded description is reported and passes. A changed `type`, `default`,
`status`, `varying` or `unit` fails — `unit` included, because MW against kW is
the one change where PyPSA and this port would go on agreeing with each other
and both be wrong about the world.

The workflow then runs `SchemaSweepSuite` against the new schema, which is the
half a diff cannot do: the diff says `Generator.foo` was added, and only the
sweep knows whether anything in this port already reads it. A new input
attribute that nothing reads and no ruling covers fails by name. What comes out
is an issue, not a red cross — a new PyPSA release is not a defect in this
repository. A generator that *cannot read the registry at all* does fail the
job, because that means the API these files are derived from has changed shape.

### Proving the drift harness actually detects drift

Both comparators had never run against a PyPSA differing from the pin, because
none existed: the newest release *is* the pinned one. So they were code that
looked right and had never been asked the question they exist to answer.

Installing an older PyPSA supplies a real version difference and points the
harness at it backwards, which exercises the same comparison:

```bash
python3 -m venv /tmp/old && /tmp/old/bin/pip install "pypsa==1.2.4" highspy
/tmp/old/bin/python reference/generate_goldens.py --into /tmp/old-goldens
python3 reference/schema_drift.py  reference/goldens/schema.json /tmp/old-goldens/schema.json
python3 reference/results_drift.py reference/goldens/results     /tmp/old-goldens/results
```

Run against 1.2.4 this reports 43 schema changes — the `piecewise` and
`maintenance` attributes 1.3.0 added — and 42 numeric differences confined to
`phase-shift` and `transformer-taps`, whose objective moves 8524.43 to 7800.0.
That confinement is the reassuring part: those are the two fixtures for the
feature the 1.3.0 bump brought in, so the comparator is finding the change that
is really there rather than reporting noise across the board.

It also found something the drift job had wrong. Against 1.2.4 the generator
raises on a 1.3.0-only attribute *after* writing all twenty-two results, so
`results/` looks complete while being the output of a run that stopped early.
The job now guards on `manifest.json`, which is written last, rather than on the
directory.

## What is here

| Path | What it is |
| --- | --- |
| `goldens/schema.json` | All 16 component types, 454 attributes: type, unit, default, and whether it may vary by snapshot. The typed store is generated from this rather than from the documentation, which describes a version rather than the one pinned. |
| `goldens/networks/<name>/` | PyPSA's own CSV directory export. This is the format L1 must round-trip, not a convenience dump. |
| `goldens/results/<name>.json` | Linear power flow and optimisation outputs that L2 must reproduce within documented tolerances. |
| `goldens/manifest.json` | Versions used, and per-network and per-directory summaries of what was written. |
| `goldens/standard_types/` | PyPSA's line and transformer type library. Not part of any network export — see below. |

## What a regeneration diff means

Two kinds of churn are expected and say nothing:

**The HDF5 containers rewrite themselves.** Exporting the same network twice
gives byte-identical files, but a file written today differs from the committed
one — 47409, 47483 and 47497 bytes for the same three-bus network across runs —
while every variable, dimension and attribute compares equal. It is container
layout, not content. Re-exported binaries whose content is unchanged are worth
reverting so the diff stays reviewable.

**`scigrid-de`'s optimal dispatch is not unique, and PyPSA does not pick the
same one twice.** Six runs in fresh processes land on exactly two answers,
agreeing on the objective to 2e-8 relative and differing by up to 750 MW at
individual generators. The cause is upstream of the solver: `find_cycles`
returns 364 cycles either way but a basis of either 2372 or 2469 nonzeros, and
the 97-nonzero difference is exactly what shows up per snapshot in the LP handed
to HiGHS. `PYTHONHASHSEED` does not pin it. Both bases span the same cycle space
and both optima cost the same, so this is a property of the network rather than
a defect — but it does mean the `optimize` dispatch frames on that network
cannot gate an implementation, and the golden says so in a `dispatch_note`
beside them.

## The standard type library

`goldens/standard_types/` holds PyPSA's 59 line types and 14 transformer types,
which appear in **no** network export: `export_to_csv_folder` drops exactly the
rows a fresh `Network()` was born with, on the correct grounds that they are
library data. PyPSA's reader repopulates them from the installed package, and a
reader outside Python cannot.

This matters because `scigrid-de` is unreadable without them — all 852 of its
lines carry `x = 0` and a type name, and the impedance comes from
`x_per_length x length / num_parallel`. The port ships its own copy as a
resource, and a test holds that copy to this one, so a version bump that changes
an impedance fails a comparison instead of silently changing every answer on a
typed network.

## Two things the schema already settles

**Time-varying data is stored per entity, not per attribute.** In
`ac-dc-meshed`, `p_max_pu` varies for three of six generators; the other three
fall back to their static value. The store has to model "static default plus
per-entity overrides", not a dense snapshot-by-entity matrix for every
attribute — reproducing that is the difference between matching PyPSA's files
and merely being equivalent to them.

**The CSV export omits columns that were never set** — not columns whose values
equal the default. `buses.csv` in `ac-dc-meshed` carries six columns out of Bus's
nineteen attributes, and two of those six (`x`, `y`) hold exactly the default
value. That is provenance, not content, and it is not recoverable from the file,
so a reader must preserve the column set it was given rather than recompute it.

**Networks carry columns the schema does not describe.** `buses.csv` has a
`country` column and `carriers.csv` has `marginal_cost`, `efficiency` and
`capital_cost` — none of which appear under `Bus` or `Carrier` in
`schema.json`. PyPSA's component model is deliberately extensible, so these are
normal input rather than corruption, and L1 must preserve unknown columns
verbatim. `schema.json` is the authority for defaults and variability, not for
which columns may appear.

**`snapshots.csv` is not just an index.** Its header is
`,snapshot,objective,stores,generators`: pandas' positional index, the label,
then three weightings that scale each snapshot's contribution to the objective
and to storage accounting. Reading the first field as the label yields the row
number, which looks plausible and is wrong.

Per-file exported headers are recorded in `manifest.json` as
`exported_columns`, which is what a reader and writer can be held to — the
in-memory column set is larger (Bus: 14 loaded against 6 exported) and would be
an unmeetable target.

## Versions

Pinned at PyPSA 1.4.0 (pandas 3.0.6, numpy 2.5.4, Python 3.14). Note the migration brief
cites PyPSA 0.30.2 documentation; 1.x reorganised the component API, so the
schema here is the authority for what the port targets.

## Prima in place of HiGHS

`test_prima_solver.py` builds every golden network with the generator's own builders, solves it
with [Prima](https://github.com/oluies/prima) through `prima_lp.linopy` -- PyPSA's model, Prima's
answer, PyPSA's post-processing -- and compares with what HiGHS recorded here: the objective
always, and dispatch, flows and prices where the determinacy record says they are unique.

```bash
# prima-lp at `primaVersion` in build.sbt, highspy and linopy as CI pins them (ci.yml)
uv pip install --python reference/.venv/bin/python "prima-lp[pypsa]==0.4.1" "highspy==1.16.1" "linopy==0.10.1"
./reference/.venv/bin/python reference/test_prima_solver.py            # every network
./reference/.venv/bin/python reference/test_prima_solver.py scigrid-de # or some
```

All 43 networks with a recorded optimum agree. The file says where the comparison stops and
why: faces of optima are skipped rather than compared, a mixed-integer network has no prices
from branch-and-bound, and one network's prices are a face the determinacy probe misses.

`test_prima_scenarios.py` takes the same networks off their recorded points: each is rebuilt,
pushed into a scenario -- load up 30% or down 40%, branches at half capacity, renewables at half
availability, every marginal cost jittered, a hundredfold load -- and solved by HiGHS and by
Prima in the same run. The outcome and the objective have to agree, and Prima's answer has to
carry its own certificate, computed from linopy's matrices: primal and dual residuals and the
duality gap, so the check does not depend on two solvers breaking ties alike.

```bash
./reference/.venv/bin/python reference/test_prima_scenarios.py                   # 42 networks x 7 scenarios
./reference/.venv/bin/python reference/test_prima_scenarios.py store-bank congested
```

All 294 agree. Before Prima 0.2.0, four did not: hundredfold-load networks with nothing that
can be built to meet the load, which HiGHS proves infeasible and Prima, with presolve on, ran
to its iteration limit ([oluies/prima#27](https://github.com/oluies/prima/issues/27)). A scenario known to disagree goes in `KNOWN`, strictly: once it agrees, the
run fails until the entry is removed.

`scigrid-de` is left out of that run, since each of its solves takes a minute or two, and
`.github/workflows/prima-scigrid.yml` runs its seven scenarios weekly instead, with tolerances
loosened to the 1e-6 it is solved to. All seven agree. Its first run found a presolve bug that
left one binding bound's dual at zero
([oluies/prima#80](https://github.com/oluies/prima/issues/80)), fixed in Prima 0.4.1.
