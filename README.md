# noaidi — PyPSA on the JVM

A port of [PyPSA](https://github.com/PyPSA/PyPSA) to Scala 3, built
libraries-first: each layer of the dependency stack becomes a standalone,
tested Scala module before any power-system domain logic is written on top of
it.

Effects and concurrency go through ZIO; numeric kernels are isolated behind a
small interface so they can later be staged to GPU or to hardware
(Spatial/Chisel) without touching the algorithms that call them. The GPU spike
went through Cyfra → SPIR-V/Vulkan; [`HPC.md`](HPC.md) argues CUDA via Panama is
the better target for the hardware actually in prospect, and the point of the
interface is that this is a backend choice rather than a rewrite.

## Current state

**Prima**, the LP solver, is implemented and validated. It started here and now has its
own repository, [oluies/prima](https://github.com/oluies/prima), with a Rust port and Python and JavaScript
packages; this build takes it from Maven Central as `io.github.oluies:prima-core`. On top
of it sit the L0
network data model and the first two L2 physics modules — linear optimal power
flow and linear power flow — each gated on golden-file comparison against a
pinned PyPSA.

Prima came first because it is the highest-risk and most reusable piece: a
GPU-accelerated first-order LP solver in Scala did not previously exist, and
every optimisation feature of PyPSA — economic dispatch, LOPF, SCLOPF, unit
commitment — depends on it. Linear power flow does not, and `network-pf`
accordingly does not depend on Prima: it is a linear solve rather than an
optimisation.

| Module | What it is |
| --- | --- |
| Prima (dependency) | The LP solver: restarted PDHG, presolve with duals, branch-and-bound for MILP, and an ojAlgo backend used here in tests. Developed at [oluies/prima](https://github.com/oluies/prima); consumed from Maven Central as `prima-core` (JVM) and `prima-core_sjs1_3` (Scala.js), version `primaVersion` in `build.sbt`, which also selects the `prima-lp` release from PyPI that CI compares with HiGHS. |
| `network-model` | L0: the PyPSA network data model and topology — schema-driven, round-tripping PyPSA's CSV directory format, single-period and multi-period alike. Ships PyPSA's standard line and transformer type library, which no network export contains. |
| `network-lopf` | L2: linear optimal power flow with storage, stores, capacity expansion, delayed links and multi-investment periods, N-1 security-constrained LOPF, and unit commitment via Prima's branch-and-bound. |
| `network-io` | L1: PyPSA's netCDF export, read into the same model the CSV reader produces. |
| `network-pf` | L2: power flow — linear (one SPD solve per sub-network) and non-linear Newton-Raphson AC. No LP solver involved. |
| `network-stats` | L3: PyPSA's `statistics` in SQL. Loads a solved result into an in-memory DuckDB and answers metrics as queries. A consumer of the solve — nothing below it knows it exists, and the cross-build is untouched. All nineteen metrics over every component including `Load` and branches at every one of their ports — a port past the second was refused by name until `multi-port-link` existed, a four-port electrolyser whose by-products are 160 of a 400 `supply` group and whose two hydrogen ports make it a transmission branch under PyPSA's any-two-ports rule; zeroing its two by-product efficiencies moves the objective from 8,850 to 15,650 — all seven grouping dimensions, per-period grouping, and a per-group determinacy measurement in the goldens so a metric over a degenerate optimum is skipped rather than compared — and that probe now tests at the consuming suite's own tolerance rather than at a 1e-2 absolute floor calibrated on megawatt-hours, which is what three accumulated patches were each working around; and the group floor is per metric rather than one absolute value, which is zero for the fourteen metrics that produce no solver artefact at all — measured — so a real group down to 4.96e-06 is now checked for presence instead of being suppressed by a floor placed for a cancellation residue in another metric. The last three read the bus marginal price, which is a DUAL, so the suite measures per network whether the prices themselves agree before comparing a metric built on them: below 1e-6 on 31 of the 39 goldens and a different vertex on the rest, up to 22.3; see [`docs/network-stats-design.md`](docs/network-stats-design.md). |

1,076 tests in 42 suites pass in the aggregated build. Prima's own suites -- the ojAlgo ladder, Netlib,
OR-Tools and the GPU backend -- moved with it and run in [its repository](https://github.com/oluies/prima); the
figures below were measured here, before the move.

Prima is also checked from PyPSA's side, on every pull request. PyPSA builds each golden
network's linopy model and Prima solves it in place of HiGHS through
[`prima_lp.linopy`](https://github.com/oluies/prima), so PyPSA's own post-processing runs on
Prima's answer. All 51 networks with a recorded optimum agree with what HiGHS recorded. Then
50 of them are pushed into seven scenarios each -- load up and down, branches at half
capacity, scarce renewables, jittered costs, a load nothing can meet -- and solved by both
solvers in the same run: all 350 agree on outcome and objective, and each optimal LP answer
is held to its own certificate from linopy's matrices -- primal and dual residuals and the
duality gap -- so the check does not depend on two solvers breaking ties alike. That sweep
is what found a presolve bug that hid infeasibility
([oluies/prima#27](https://github.com/oluies/prima/issues/27)), fixed in Prima 0.2.0. See
[`reference/README.md`](reference/README.md).

### Performance on scigrid-de

`scigrid-de` is the largest golden: 585 buses, 60,552 columns and 23,688 rows. Timed with
`KernelSplit scigrid-de <tol> <backend> <method>` on Prima 0.6.1, JDK 27, an Apple M5 Pro
(6 performance and 12 efficiency cores), median warm solve with methods interleaved. Every
run of a method gave the same bits.

| tolerance | backend | averaged | Halpern (default) | speed-up | iterations, A → H |
|---|---|---:|---:|---:|---:|
| 1e-4 | one thread | 7.8 s | 5.1 s | 1.53× | 14,848 → 11,904 |
| 1e-4 | `ParallelKernels(4)` | 4.1 s | 2.4 s | 1.69× | 14,848 → 11,904 |
| 1e-6 | one thread | 211 s | 102 s | 2.07× | 334,016 → 155,520 |

Load average was 7–9 for the 1e-4 rows and 9–15 for the 1e-6 row, so the 1e-6 times are
pessimistic: on a quieter machine the same iteration counts took 172 s and 65 s
([oluies/prima#38](https://github.com/oluies/prima/issues/38)). Halpern also ends closer to
HiGHS's objective, 1.2e-5 against 1.0e-4 relative at 1e-4. The whole test suite runs about
40% faster on it.

#### Against PyPSA with HiGHS, over longer horizons

The same network end to end on both sides: read, build and solve, with scigrid-de's day tiled
to a week and to four weeks in PyPSA and exported, so both read identical CSVs. PyPSA 1.4.0
with HiGHS 1.16.1, against noaidi on Prima 0.7.1 with Halpern at 1e-4. Median of four
interleaved runs, load average 4-9, Python's 2-4 s for importing PyPSA left out.

| horizon (columns) | HiGHS interior point | HiGHS simplex | Prima, one thread | Prima, `ParallelKernels(4)` |
|---|---:|---:|---:|---:|
| 1 day (60,552) | 2.7 s | 3.5 s | 5.5 s | **2.1 s** |
| 1 week (423,864) | 23.9 s | 67.9 s | 39.2 s | **21.4 s** |
| 4 weeks (~1.7 M) | 228.9 s | -- | **163.5 s** | **79.7 s** |

Prima's iterations barely move with the horizon, so its time grows about linearly (5.3, 38.5,
160 s on one thread), where the interior point grows about ten-fold per fourfold size (1.6,
22, 222 s). So the one-thread curves cross between one week and four, and with four threads
around a week. noaidi's model build is also faster, 3.2 s against 6.1 s at four weeks, but the
solve dominates.

What the table does not say: HiGHS's answers are exact, and Prima's stop at 1e-4, 6e-6 to
1.2e-5 from HiGHS's objective. At 1e-6 Prima takes about thirteen times the iterations, which
puts HiGHS ahead again at these sizes. And a tiled day is a size test, not a realistic month.

Against Netlib — the first oracle here independent of ojAlgo — 16 of 19 feasible
instances solve to optimality, agreeing with the published optima to 2.2e-08 or
better, and **none of the 29 infeasible instances is reported optimal**.
Presolve moved that from 14 to 16 and settles four infeasible instances without
iterating at all.

Worst relative objective disagreement with ojAlgo across the validation ladder
is 4.9e-10 on macOS/aarch64/JDK 26 and 5.874e-10 on Linux/x86_64 — a difference
between configurations rather than between solvers, unchanged across two major
versions of ojAlgo, and asserted not to exceed 1e-8.

The two configurations differ in architecture *and* JDK, so which one explains
the gap is open. CI ran the ladder on JDK 21 and JDK 25 on the same Linux host
and both reported 5.874e-10 — agreement to the four digits the report prints,
which rules out JVM sensitivity *between those two versions* and no more than
that: the macOS figure was taken on JDK 26, which is in neither matrix.
Architecture remains the leading hypothesis and is not established. aarch64 Linux
is the cell that would settle it — see [`HPC.md`](HPC.md).

- [`ARCHITECTURE.md`](ARCHITECTURE.md) — how the pieces fit together and why.
- [`HPC.md`](HPC.md) — a plan for running this on NAISS Arrhenius, and what it would change.
- [Prima's `NOTES.md`](https://github.com/oluies/prima/blob/main/modules/prima-core/NOTES.md) — the numbers,
  the numerical caveats, and the known gaps.
- [`docs/pypsa-and-noaidi.md`](docs/pypsa-and-noaidi.md) — the same constraint written
  in PyPSA's linopy and in this port, side by side, and what each stack is better at.
- [`docs/network-stats-design.md`](docs/network-stats-design.md) — why DuckDB sits
  downstream of the solve rather than underneath the network, and the six things
  building the first two metrics proved the design note had wrong.
- [`modules/demo-js/README.md`](modules/demo-js/README.md) — Prima and the model layer
  compiled to JavaScript, what that costs, and what still bounds it.

### What the GPU investigation found

Three findings, in the order they changed the plan.

**Cyfra is float32-only, on every target.** Version 0.1.0-RC1 exposes `Float32`,
`Int32` and `UInt32` and nothing else — verified against the published jar and
against `main`, which has no newer published release despite tags through
`rc7`. This is not an Apple limitation being inherited: a Cyfra backend runs
single precision on NVIDIA hardware that could do better. Apple GPUs offer no
fp64 through Vulkan or Metal either, since Metal has no `double` type at all and
MoltenVK therefore cannot expose `shaderFloat64`.

So reduced precision is the normal case for every accelerator in prospect, which
makes the mixed-precision path a prerequisite for a GPU backend rather than a
follow-up to one. `Float32Kernels` runs the same arithmetic on the CPU with
every operation rounded to float32, and `MixedPrecision` composes it with a
double-precision refinement. Building that first isolates the algorithm's
precision sensitivity from SPIR-V correctness and driver behaviour — a GPU
experiment would confound all three.

**The measurements are mixed, and that is the honest headline.** Double-precision
work removed against a cold solve: 75% on the PyPSA-shaped dispatch fixture at a
1e-9 tolerance and 100% at 1e-6, 35–70% on mid-size random instances, and on
dense random LPs a median 24–26% at 1e-6 over ten draws of the same shape,
break-even at 1e-9. One of those ten draws costs −621% at 1e-6 (−443% on the other
host, since iteration counts on the largest dense instances are
platform-specific; NOTES gives both). It is the one the ladder happens to carry,
which is how that number came to be reported as a property of reduced precision
rather than of the instance. Tracing it puts
the loss in a 200-iteration window where a restart re-centres on a point a
thousandfold worse than the one it started from; NOTES records why the obvious
fix for that costs the infeasible fixture 360× its iterations. The underlying
pattern is unchanged: float32 reaches 1e-5 on the 600-variable instance in 1,792
iterations where a cold solve needs 35,392 for 1e-9 (26,048 on the other host —
the ratio is the point, not the pair) — the first digits are nearly free and the
last cost everything, so a float32 device removes only the
cheap prefix unless the caller's tolerance is loose enough for it to deliver the
whole answer.

**CSR SpMV does run on the GPU.** This was the gating question for the Cyfra
backend, and it was genuinely open: SpMV is the one kernel PDHG cannot do
without, and it is the one Cyfra was not designed around — its demonstrated use
is dense arrays and ray tracing, where every invocation does identical work. A
CSR row needs an indexed gather through a column-index buffer and an inner loop
whose trip count is known only at runtime and differs per row.

Both are expressible, and verified end to end on Apple M5 Pro through MoltenVK
against the CPU reference:

```scala
GSeq.gen(start, p => p + 1)      // start = rowPtr(row)
  .takeWhile(p => p < end)       // end   = rowPtr(row+1) — the runtime bound
  .limit(maxRowNnz)              // static cap SPIR-V needs
  .map(p => GIO.read(values, p) * GIO.read(x, GIO.read(colIndices, p)))
  .fold[Float32](0.0f, _ + _)
```

The nested `GIO.read` is the indexed gather the question hung on.

One measurement came out of it. Reusing a single built program across 25
dispatches costs 17.3 ms on the first and a median of 1.4 ms thereafter, which
is consistent with SPIR-V compilation being hoisted out of `execute` and paid
once — the property that makes per-matrix specialisation a per-solve cost rather
than a per-iteration one.

**The full backend now exists, it is correct, and it is a thousand times slower
than the CPU.** `CyfraKernels` implements every `Kernels` operation (nine since Prima 0.3.0), passes
`KernelContractSuite` unchanged — the same file the reference backend is held
to — and solves whole LPs to the reference objective with `MixedPrecision`
finishing on the host. Microseconds per iteration:

| instance | CPU fp64 | CPU fp32 | GPU fp32 | GPU setup |
| --- | --- | --- | --- | --- |
| economic-dispatch (21 variables) | 0.2 | 0.3 | **4,082** | ~0 |
| random-60x30 | 0.6 | 0.8 | **3,787** | 22 ms |
| random-200x120 | 2.2 | 4.3 | **3,679** | 41 ms |

Each figure is a slope rather than a division: every backend runs the same solve
under two iteration caps, so what an iteration costs is separated from what
starting one costs instead of being averaged together with it. The GPU column
moves by about ten per cent between runs — read it as "about four milliseconds".

The ratio is not the point; the flatness is. Across a tenfold change in problem
size the GPU column does not move, and neither does the cost of a single
operation across a thousandfold change in vector length — a bare dispatch is
~45 µs at 64 elements and at 65,536. The arithmetic is free and the launch is
everything. A PDHG iteration is about seventeen launches, which is the 4 ms.

Two of those launches are avoidable in principle and not through this interface.
A scalar argument costs five times a bare dispatch, because every buffer Cyfra
allocates is device-local and there is no host-visible one to ask for, so
`alpha` and `beta` travel through a staging buffer and a copy command buffer.
And sixteen dispatches chained into one execution cost 192 µs against 328 issued
separately — which `Kernels`, a call-at-a-time interface, cannot use. NOTES has
the measurements and what would have to change.

So the value question is answered for this release of Cyfra, in the negative,
and the feasibility question is answered completely. Neither could have been
settled by argument.

## Building

Requires JDK 21+ and the sbt version pinned in `project/build.properties`, which
is the only place it is written down -- naming it here as well is how it came to
say 2.0.6 against a build pinning 2.0.9. CI runs the suite on 21, 25 and
27, plus 28 early access, which reports and does not gate; development is on 27. Nothing in the build sets a `--release` floor, so 21 is
what is *tested* rather than what is enforced.

```bash
sbt testFull          # all modules
sbt crossJs           # link the Scala.js demo
```

Use `testFull`, not `test`: under sbt 2 the `test` task is incremental and will
report success having run nothing.

The cross-solver report, the OR-Tools backend and the GPU backend are Prima's, and are
built and run in [its repository](https://github.com/oluies/prima).

## Using the solver

Prima is an ordinary dependency, so any sbt project can use it the way this one does:

```scala
libraryDependencies += "io.github.oluies" %% "prima-core" % "0.7.1"
```

```scala
import io.github.oluies.prima.*

val b = LpProblem.builder(2)
b.objectiveCoefficient(0, 2.0)
b.objectiveCoefficient(1, 3.0)
b.bounds(0, 0.0, 6.0)
b.bounds(1, 0.0, 10.0)
b.equalityConstraint(Seq(0 -> 1.0, 1 -> 1.0), 10.0)

val (problem, rows) = b.build()
val solution        = Pdhg.solve(problem)

solution.status          // SolveStatus.Optimal
solution.objectiveValue  // 24.0
solution.primal          // IArray(6.0, 4.0)
rows.originalDuals(solution.dual)  // duals in the caller's own row numbering
```

Rows are written as two-sided bounds (`lo <= a'x <= hi`), which is how
power-system constraints are naturally expressed; the builder converts to the
equalities-then-inequalities standard form the solver needs and hands back the
mapping required to read duals in the original numbering.

Under ZIO, with `prima-zio` added the same way:

```scala
import io.github.oluies.prima.zio.PrimaZio

PrimaZio.solve(problem)                     // Task[LpSolution], interruptible
PrimaZio.solveAll(problems, parallelism = 8) // ZStream fan-out over a sweep
```

## Roadmap

The migration order from the brief. Prima and the GPU groundwork are done;
everything from the foundation layer up is ahead:

1. ~~**Prima**: restarted PDHG LP solver, fp64 reference, validated against ojAlgo.~~ ✅
2. ~~**Reduced precision**: `Float32Kernels`, warm start, `MixedPrecision` with fp64 refinement.~~ ✅
3. ~~**Cyfra feasibility**: CSR SpMV on the GPU, matching the CPU reference.~~ ✅
4. ~~**Prima GPU**: the remaining seven kernel operations behind `Kernels`, then a timing against the CPU reference, then validation against an independent implementation of the same algorithm.~~ ✅ `CyfraKernels` passes the whole kernel contract and solves LPs to the reference answer; the timing says it is ~4 ms per iteration against 1–3 µs on the CPU, flat in problem size, because the cost is per launch. The algorithmic half of the cuPDLP-C item is answered without a GPU: OR-Tools ships **PDLP**, Google's own restarted PDHG. Held to the same tolerance on the same instances, the two agree exactly wherever the solve finishes inside a few restart periods, and stay inside a factor of two where it does not — on the largest dense instance Prima is 8% worse than the reference on one host and 21% better on the other, which is a platform effect rather than either implementation. That is a claim no simplex can make, since the restart schedule and step-size rule are what an iteration count measures. What still needs CUDA hardware is a device timing and an fp64-on-silicon check, neither of which is a question about whether the algorithm is right. The dense-instance warm-start regression that gated the whole item is resolved: it was one draw of ten, the validation report now sweeps the family rather than the single instance, and what a float32 device buys is a median quarter of the double-precision work at 1e-6 and nothing at 1e-9 — the cheap prefix, as the mixed-precision measurements already argued.
5. ~~**L0 foundation**: typed columnar store, CSV round-trip, sub-network topology.~~ ✅ (dense linear algebra deferred to L2, where Newton-Raphson needs it)
6. ~~**L1 I/O and solver plumbing**: CSV round-trips PyPSA byte-for-byte and netCDF reads into the same model; a solver-agnostic modeling layer over ojAlgo, OR-Tools and Prima.~~ ✅ `prima-model` is the layer — named variables, linear expressions, and duals mapped back to the rows as the caller wrote them — and `prima-ortools` is the third backend, so one model is solved by a first-order method, a pure-JVM simplex and GLOP, and they agree on flows and prices. `Lopf.solve` and `Sclopf.solve` now take an `LpSolver` too. PyPSA's own `.h5` is pandas' PyTables layout with pickled column metadata and is still not read — see NOTES.
7. **L2 physics**: LPF matches PyPSA's voltage angles to 1e-9 and its line flows and slack dispatch to 1e-6 on every reference network, `scigrid-de` included — 585 buses, 852 lines and 96 transformers, where every impedance comes from a standard type name rather than from a file. LOPF matches PyPSA's objective, dispatch and line flows on the dispatch fixture, and its objective under a binding CO2 cap; nodal prices agree wherever the dual is unique and are a different point of the same optimal dual face elsewhere — settled, see NOTES. Newton-Raphson AC power flow matches PyPSA's voltage magnitudes and angles to 1e-9 on both fixtures that have one. Its DC counterpart is not implemented because the pinned PyPSA does not implement it either — see NOTES. A phase-shifting transformer is modelled in both the linear flow — where it moves 297 MW on the reference fixture, and was silently dropped before because no code read the attribute — and the AC path, along with off-nominal tap ratios and the transformer T model. Those three were refused until the assumption behind the refusal was tested: an asymmetric `Y` needed no solver change at all, and the admittance matches PyPSA's angles to 3e-16. Unit commitment reproduces PyPSA's schedule, dispatch and objective on a purpose-built fixture, solved by Prima's own branch-and-bound, and SCLOPF reproduces PyPSA's N-1 secure dispatch via outage distribution factors. Storage carries state across snapshots — the one constraint here that is not separable by snapshot — which makes `scigrid-de` the first realistic network the port optimises: 60,552 variables, solved to 1e-4 in 5.1 s and to 1e-6 in about 100 s on one thread with Prima's Halpern method, the default here since #221 -- see *Performance on scigrid-de* above. Capacity expansion makes `p_nom` a decision, reproducing PyPSA's objective and chosen capacities on `ac-dc-meshed` and `storage-hvdc` — the last two stock examples the port could not touch. `Store` is modelled too: one signed power variable, no efficiencies and no power rating at all. Ramp limits and the `e_sum_max`/`e_sum_min` energy budgets are built as well — both were silently dropped before, for the same reason the phase shift was, and dropping the budgets under-priced the reference answer by 23,280. A dispatch set point is honoured: `p_set` on a generator or a controllable branch pins that column at every snapshot it covers and at none the asset does not exist at, which is `define_fixed_operation_constraints` applied to the two of PyPSA's six components that were neither refused nor built here. It was silent, and an existing fixture was triggering it — `ac-pf-pv` has shipped a generator `p_set` for as long as the gap existed, costing 2,650 against PyPSA's 7,650, and nothing compared that network's LOPF result until a statistics metric iterated the manifest. It is a row rather than a tightened column bound, because PyPSA bounds a non-extendable dispatch with rows and adds the equality on top, so a set point above a unit's own ceiling is an infeasibility upstream and would be an empty bound range — a crash rather than a verdict — here. A committable generator was then refused by LOPF rather than solved with the flag ignored, which cost 18,500 against PyPSA's 17,000 — dearer, not cheaper, because dropping the status turns `p_min_pu` into a floor the unit can never leave. It is built now: unit commitment on a network, the status, start-up and shut-down rows inside the LOPF and solved by branch-and-bound, matching PyPSA's 40,685 on the three-bus `network-commitment` golden and its 17,000 on the single-bus one. A link may deliver late: `delay` shifts its output into a later snapshot, measured in elapsed time against the `generators` weighting rather than in snapshots, and `cyclic_delay` wraps what is still in flight at the end of the horizon. It was refused before, having been silently delivered instantly for 500 against PyPSA's 9,000; implementing it took one new file, because shifting the receiving term changes which column a balance row references and nothing else. Multi-investment periods are modelled too, which was the other silent mis-solve: nothing read `investment_periods.csv` at all, so a network whose cheap generator is built in the second period cost 2,000 against PyPSA's 17,000. Snapshots are now `(period, timestep)` pairs through the model layer, the CSV round-trip and the netCDF reader; an asset is active only between its `build_year` and the end of its `lifetime`; and every cost carries its period's discount factor while a global constraint sums against its `years` — two columns of one small file that do different jobs. PyPSA gates those two columns on `multi_investment_periods=True` and the activity window on the snapshot index instead, so it will mask a network by build year and then charge every period undiscounted; this port applies them whenever the index carries periods, which is PyPSA's flagged behaviour. That had been an unvalidated choice: the generator passed no such flag anywhere and the only multi-period fixture held both weightings at 1.0, so reading either, swapping them or ignoring both gave the same answer. `investment-periods-discounted` is the fixture that can tell — `objective` [1.0, 0.6], `years` [10, 5], and a CO2 cap that is slack unweighted and binding weighted, where swapping the two columns is 67,000 against PyPSA's 11,100. Capacity expansion *across* periods is modelled too, which took lifting a refusal that was wrong about why: PyPSA does not give each build year its own asset, it keeps one capacity variable and charges its capital once per period the asset exists in, so `wind` active in both periods is charged `120 x (1.0 + 0.5)` per MW and a unit built in 2040 is charged `60 x 0.5`. What was actually missing was that coefficient and three masks — an extendable column had never been through the activity window at all, because its limits live in rows rather than in its bound, so a unit bidding 5 against a backstop at 100 ran ten years before it was built. Pinning the column is not enough either: the lower capacity row reads `p − p_min_pu · p_nom >= 0`, which with `p` pinned to zero forces the *capacity* to zero, so a must-run unit absent from one period would never be built — PyPSA masks both rows and so does this. And `objective_constant` carries the sunk capital under the flag — which it did not until the pin moved to PyPSA 1.4.0. Through 1.3.0 upstream computed that term in both branches of `define_objective` and appended it only in the single-period one, so a multi-period objective included it and the constant read zero; this port reproduced that rather than correcting it. 1.4.0 appends it in both, so `investment-periods-expansion` moved from an objective of 20,175 with a constant of 0 to 16,275 with 3,900, and the total system cost is unchanged at 20,175 — which is why the tests keyed to that fixture now assert the total, the one figure invariant across the split. An `overnight_cost` is annuitised now rather than refused: `periodized_cost` reads `capital_cost` only when `overnight_cost` is NaN, which is its default, so a network setting the other was charged a per-unit cost wrong by the annuity factor — twelve-fold on a 25-year asset at 7%. All three branches of PyPSA's `annuity` are built, and two of them are reachable from the schema defaults rather than exotic, since `lifetime` defaults to +inf and `discount_rate` to NaN. `annuitised-capital` weighs its snapshots to half a year deliberately, because a horizon of exactly one year makes the `nyears` factor an equivalent mutant. Implementing it found that `network-stats` had been reading the raw `capital_cost` column, which agreed with upstream only while the annuity was refused: PyPSA keeps two coefficients, one with `fom_cost` for the objective and one without it for `statistics.capex`. Commitment on a multi-period network stays refused: a different formulation rather than the same one with an extra factor. A modular capacity was refused beside it and is built now, as a mixed-integer problem solved by Prima's branch-and-bound -- on the `modular-capacity` golden PyPSA builds whole modules for 7,085 against the relaxation's 6,660.83, and so does this port; on `ac-dc-meshed` with every generator modular, Prima 0.7.1 proves PyPSA's optimum at 1e-6 in about 13 s, where earlier releases gave nodes up and missed it (oluies/prima#104); use 1e-6 or tighter for a mixed-integer solve. A fourth global-constraint type is built as well — `operational_limit`, a cap on a carrier's *energy*, which was the type the refusal of unknown types used as its own example of why `type` cannot be assumed. Its left-hand side is three different things at once: generation of the named carrier weighted by `snapshot_weightings.generators`, the *net depletion* of each non-cyclic storage unit and store as one variable plus a constant, and nothing at all for a cyclic one. `operational-limit` is the first golden anywhere whose three snapshot weighting columns are not all equal — `generators` is 3.0 against `objective` at 1.0 — so it is the first that can tell which column a sum reads: with `objective` in its place the cap stops binding and the answer is 2,600 against PyPSA's 2,800. `tech_capacity_expansion_limit` is built as well, which makes all five of PyPSA's types modelled: a cap on buildable capacity per carrier and optionally at one bus, whose left-hand side is one coefficient of 1.0 per capacity column and which therefore could not exist before capacity was a decision. Its `carrier_attribute` names a *carrier* rather than a column of `carriers.csv`, which is the same field meaning two different things across the five types; a blank `bus` is read as no scope, because a CSV round-trip writes an unset one as the empty string; and a branch counts at its `bus0` only. `tech-capacity-limit` is linear in the capacities on purpose — every renewable has zero marginal cost and the caps keep output below the load, so each MW displaces gas at a constant rate and nothing but the caps bounds the build, which is the only arrangement where both a network-wide and a per-bus cap bind at once and the answer is still a point. Moving the bus scope reverses the answer rather than shifting it: 18,600 against PyPSA's 19,400. The `transmission_expansion_cost_limit` carries a per-period weighting that the volume one does not — each branch's `capital_cost` scaled by the `objective` weightings of the periods it is active in, and only where the constraint is unscoped. The comment saying that weighting was "unreachable here: expansion across investment periods is a refused gap" outlived the refusal it depended on by five commits, and a review finding that filed it as stale documentation turned out to be naming a live divergence. `tx-cost-periods` separates the two readings by mutation rather than by arithmetic, because a scoped row gets no factor and so lands on exactly the unweighted answer: 84 MW and 100 against 100 and 30, on an objective gap of 12.5. A global constraint scoped to one investment period is built too, which was refused on the stated grounds that neither reading of an unscoped cap had a defensible sign — true, and both directions were measured afterwards at more than a factor of 1.7. There was nothing to guess: the two snapshot-summing types restrict their sum to that period's snapshots, the three capacity types filter their assets by activity in it, and a scope naming a period the horizon does not cover builds no row at all, which is deliberately *not* the empty-left-hand-side case the emptiness guard refuses. The refusal it replaces could not fire as written: it read a Float column as a string, so a genuinely scoped constraint died with "investment_period is Float, not a string" rather than with its own message — loud rather than silent, but explaining nothing, and untestable because no fixture had both periods and a scope. A scope on a network with no periods stays refused, because PyPSA raises `UnboundLocalError` on it. Carrier `max_growth` is built too — the one expansion feature that exists only because there are periods — and its rule is not what its name says: PyPSA charges an asset to the period picked by `active.cumsum() == 1`, which for an asset active in exactly one period stays true in every *later* period as well, so a unit retired before the second period is still counted as growth in the second and the third. Read off the built model rather than from the source, and reproduced rather than corrected: on `growth-limit` it is the difference between building 100 MW of that unit and building none of it, 212,750 against 293,500. The clip PyPSA applies to `max_relative_growth` turned out to be an equivalent mutant here and is gone — the `> 0` test that decides whether the term exists at all already does the same job — while a NaN falls through to "no relative allowance" deliberately, because a blank cell reads as NaN and refusing it would reject an ordinary network. Per-period storage cycling is built as well, which is four flags with a precedence between them rather than two options: PyPSA treats an asset as per-period when *either* of its two per-period flags is set, the cyclic one then wins over the initial one, and being per-period at all overrides the horizon-wide cycle. `storage-per-period` and `store-per-period` separate all five readings, and the gas price is dear throughout the second period on purpose — on a flatter profile the asset empties at the boundary anyway and a horizon-wide wrap is indistinguishable from a per-period one, which is what the first version of the store fixture did. The one place a per-period flag changes a row's *shape* rather than which snapshot its chain reaches back to is `operational_limit`, where an asset restarting each period depletes once per period; that is refused, ahead of the `NotImplementedError` the same function raises — which turned out to fire on two equal ten-year periods too, because upstream tests each period's `years` against 1 rather than against its neighbour. PyPSA 1.3.0 then moved the phase shift *into* the LOPF's Kirchhoff row, where through 1.2.4 there had been no shift term at all — so upstream's own two L2 models had disagreed about the same network, and this port had reproduced the disagreement deliberately. The row here gained the same term, and the two fixtures carrying a shift had to drop below 10 degrees, past which the circulating flow exceeds a transformer rating and the network has no solution to compare. That release's other three features are refused rather than mispriced, each because its default is inert and ignoring it errs cheap: maintenance scheduling, which places outages by an integer decision (since built, in unit commitment and in the LOPF on fixed-capacity generators and links, both mixed-integer); piecewise cost curves, whose breakpoints are a file beside the component rather than a column, so a model reading only the column prices the curve at a number the network does not use; and an optimisable phase shift, where the angle is a per-snapshot variable rather than a constant -- since built, against the `phase-shift-optimised` golden, where the tap moves to its bound to relieve a parallel line and the cost falls from 34,160 to 26,680.
8. **L3 features**: clustering, statistics, sector coupling, plotting.
9. **L4 acceleration**: remaining kernels onto Cyfra/MLX/CUDA, plus Spatial/Chisel for FPGA.
10. **L5 runtime**: ZIO Streams over snapshots and contingencies, Pekko cluster distribution.

From L1 onwards, every module is gated on golden-file comparison against a
pinned PyPSA version run on the same example networks. That harness exists: the
pin is the `pypsa==` in `reference/README.md`'s install command,
`reference/generate_goldens.py` records whichever version produced the goldens
into `reference/goldens/manifest.json`, and a weekly job installs the *newest*
PyPSA and diffs its component registry against the pinned one.

What that job detects is **schema** drift — an attribute added, a default or a
unit moved — plus an attribute sweep asking whether anything unaccounted for has
appeared. A release that changes a *formula* without touching the registry passes
it silently, and only regenerating the goldens finds that. PyPSA 1.3.0 happened to
do both.
