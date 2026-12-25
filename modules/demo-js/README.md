# Prima in a browser

`network-model`, `network-pf` and `network-lopf`, compiled to JavaScript with Scala.js, with
Prima's own Scala.js build (`prima-core_sjs1_3` from Maven Central; [oluies/prima](https://github.com/oluies/prima)). The page builds a real `Network`, runs it through the real `Lopf.build`, and solves
it with Prima — no server in the loop.

![the demo](public/screenshot.png)

Live: <https://oluies.github.io/noaidi/>

## What was measured

The question was not "does it compile" but "is it fast enough to put behind a slider". Two
findings, and the second is the one that matters.

All browser numbers below are from **`fullLinkJS`**, measured on the published page in
Safari, taking the fastest of three runs. That qualification earns its place: the same sweep
on `fastLinkJS` is 2–3× slower, so an unoptimised build will mislead you about this.

**Scala.js costs about 4× the JVM per unit of work.** Per column per iteration:

| | |
| --- | --- |
| JVM, `nordic-today`, 57,305 columns | **4.4 ns** |
| Safari, `fullLinkJS`, 240–1,680 columns | **16–22 ns** |
| Safari, `fastLinkJS`, same problems | 43–61 ns |

**But the iteration count is what actually limits the size**, and it does not depend on the
optimiser level — `fastLinkJS` and `fullLinkJS` report identical counts, which is the
evidence actually shown below. That it is *platform*-independent is a property of the
algorithm rather than a measurement here: PDHG is deterministic given the same problem and
parameters, and the only JVM count in this file is for `nordic-today`, a different problem.
Holding everything else fixed and lengthening the horizon:

| horizon | columns | rows | iterations | time | ns/col/iter |
| --- | --- | --- | --- | --- | --- |
| 24 h | 240 | 120 | 4,288 | 23 ms | 22.3 |
| 48 h | 480 | 240 | 16,448 | 163 ms | 20.6 |
| 72 h | 720 | 360 | 50,688 | 730 ms | 20.0 |
| 120 h | 1,200 | 600 | 53,760 | 1.35 s | 20.9 |
| 168 h | 1,680 | 840 | 47,680 | 1.28 s | 16.0 |

Seven times the columns from 24 h to 168 h, eleven times the iterations, and **fifty-six
times the wall clock**. Seven times eleven is seventy-seven, not fifty-six, and the gap is
the last column: ns/col/iter is roughly flat but not exactly, drifting from 22.3 down to 16.0
with no trend that tracks size. Taking that drift out, 77 × (16.0 / 22.3) = 56. So the per-
iteration cost is the stable term and the iteration count is the one that moves — and it does
not move monotonically either: 168 h is *faster* than 120 h because it needed 6,000 fewer
iterations on a problem 40% larger.

The reservoir's state of charge chains every snapshot to the next, and a first-order method
is sensitive to the conditioning that produces — `nordic-today` needs 233,344 iterations on
the JVM for the same reason. So the ceiling on an in-browser model is not the language: a
couple of days of a small network is comfortable, a year of a real one is not, and moving to
the JVM buys a factor of four, not a factor of a thousand. If an in-browser model has to grow,
the thing to attack is the conditioning of the storage chain, not the platform.

The iteration counts are identical between `fastLinkJS` and `fullLinkJS`, which is the
expected result and worth stating: the optimiser changes how fast each iteration runs, not
what the solver does.

## What the sliders do

The model is three buses in a triangle — so every line's removal leaves it connected, the
same reason `sclopf-families` is one — with a reservoir at A, wind and a peaker at C, gas at
B. Three of the sliders switch on the constraint families this repository ported from
NordPSA, and they are the same code the JVM runs:

- **`Stability`** — `s_h·u_h + s_g·u_g ≥ SCR·p_wind` over a linearised commitment
  (`p ≤ u`, `p ≥ m_min·u`), with NordPSA's own `s_coef` values
- **`HydroOps`** — an hourly floor under the reservoir's output
- **`BidLadder`** — the reservoir's flat bid split into three rising tiers

Raising SCR brings synchronous plant online, makes it produce, and curtails the wind when
that is not enough. That is the mechanism the whole `stability` port exists to express.

## What had to change in the ported modules

One file, and not the one expected. `java.time` — the obvious candidate, confined to
`HydroOps.scala` — needed only the `scala-java-time` dependency and no source change at all.

What did need a change was `StandardTypes`, which loads PyPSA's line-type library from a
**classpath resource**, and a browser has no classpath. The read is now in
`StandardTypeLibrary.scala`, 25 lines of its own, which `network-model-js` excludes and
replaces with a generated file embedding the same CSVs from `src/main/resources`. Generated
rather than committed, so there is still exactly one copy of the data and a line type added
to the library reaches both platforms or neither.

Otherwise: `VectorKernels.scala` is excluded (`jdk.incubator.vector`, already behind the
`Kernels` trait with `ScalaKernels` as the fallback, and unreachable anyway). `Unsafe` is two
`asInstanceOf` casts. No threads, no `Future`. `Schema.fromFile`, `CsvReader.read` and
`MpsReader.fromFile` link out as unreachable — a browser fetches over HTTP, which is what the
page does, and `Schema.fromJson` then parses the schema with the same code the JVM uses.

## Cross-compilation, and what is actually checked

`sbt crossJs` links the demo: `fullLinkJS` on `demoJs`, which covers `network-model`,
`network-pf` and `network-lopf` transitively, against the published `prima-core_sjs1_3`.
Linking is what fails on a JVM-only class the reachability analysis cannot drop; compiling
alone does not, which is how the classpath resource in `StandardTypes` was found.

What it no longer does is run Prima's suites on JavaScript. Those cross-compiled suites --
the kernel contract and its float32 case, which matters most here because Scala.js
implements `Float` arithmetic through `Math.fround` -- moved with Prima and run in
[its repository](https://github.com/oluies/prima), against the same Scala.js artifact this page links.

`network-pf` and `network-lopf` run no tests on JavaScript: they read fixtures from
`reference/goldens`, which a browser has no filesystem to reach. Porting those would mean
bundling the fixtures, and the demo already exercises the same code end to end.

## Which modules are ported

| ported | not ported, and why |
| --- | --- |
| `network-model` | `network-io` — HDF5 through `jhdf`, and no filesystem to point it at |
| `network-pf` | `network-stats` — DuckDB is a native library |
| `network-lopf` | |

Prima's own Scala.js modules (`prima-core`, `prima-model`, `prima-mps`) are built and
published from its repository.

Not a `crossProject`: that moves every source file into a `.jvm`/`.js` layout and touches
every module depending on these three. The JS projects point `unmanagedSourceDirectories` at
the existing sources instead, so there is one copy of the code and the JVM build is
untouched.

## Sizes

| | |
| --- | --- |
| `fastLinkJS` | 1.7 MB |
| `fullLinkJS` | 1.07 MB |
| `fullLinkJS`, gzipped | **171 KB** |

`fullLinkJS` is worth the extra link time for more than the download: it is also 2–3× faster
at run time, which is why every number in this file comes from it.

## Running it locally

```bash
sbt demoJs/fullLinkJS
cp target/out/sjs1/scala-3.10.1/demo-js/demo-js-opt/main.js modules/demo-js/public/
cp reference/goldens/schema.json modules/demo-js/public/
cd modules/demo-js/public && python3 -m http.server 8731
```

`main.js` and `schema.json` are build outputs and are not committed; `.github/workflows/pages.yml`
produces them the same way for the published page.

## Would a GPU help?

Not in a browser, and the reason is the algorithm rather than WebGPU. `Kernels` is already
the abstraction a GPU backend plugs into — `prima-cyfra` is one — but PDHG's adaptive
step-size rule needs three reductions **per iteration** (`||dx||²`, `||dy||²` and
`dy · K dx`) and branches on the results inside the iteration. Since Prima 0.3.0 they come
back from one call, `squaredNormsAndDot(dx, dy, kdx)`, so a backend can return all three
from one sync. On Vulkan you can wait on a fence cheaply; in JavaScript you cannot block at
all, so that sync becomes an awaited buffer mapping. At 48,000 iterations that is 48,000
round trips -- a third of the 144,000 that three separate reductions cost, and still a wait
inside every iteration, which is what loses to doing the arithmetic on the CPU. The KKT
check is every 64 iterations and is not the problem; the step-size rule is.

The sizes here make it moot anyway — 1,680 columns is far below where a GPU pays for its
dispatch overhead. It would become a real question only at `nordic-today`'s 57,305 columns,
and by then the 233,344 iterations are the thing to fix first.
