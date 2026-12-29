package org.noaidi.lopf

import java.nio.file.{Path, Paths}
import org.noaidi.network.{CsvReader, Schema}
import io.github.oluies.prima.{LpProblem, LpSolution, PdhgMethod, PdhgParams, Pdhg, SparseMatrix}
import io.github.oluies.prima.kernels.{KernelCapabilities, Kernels, ParallelKernels, ScalaKernels,
                                      VectorKernels}

/** Where a PDHG solve's time actually goes, per kernel operation.
  *
  * `NOTES.md` records one performance number for a realistic network — 281,792
  * iterations in 145 s on `scigrid-de` — and reasons from it that the sparse
  * matrix-vector product is the workload worth moving. That is the standard
  * expectation for a first-order method and it is probably right, but nothing
  * here had measured it: the 145 s is a whole-solve figure, and a decision about
  * which kernels to vectorise or move to a device needs the split rather than
  * the total.
  *
  * This is not a microbenchmark and does not try to be. It runs the real solve
  * with the real matrix and attributes wall clock to the nine operations
  * `Kernels` declares, which is the question a backend decision actually turns
  * on — a microbenchmark of `axpby` in isolation would report a number that no
  * amount of arithmetic converts into "and therefore SIMD would buy N% here".
  *
  * ==What the numbers are and are not==
  *
  *   - `System.nanoTime` is read twice per kernel call. At roughly 25 ns a pair
  *     against calls that touch tens of thousands of doubles, that is under a
  *     tenth of a percent — but it is charged to every operation equally, so it
  *     inflates the *cheap* ones' share slightly. Call counts are reported
  *     alongside the times so a reader can see which rows that could matter for.
  *   - It runs single threaded on one machine and reports one run. Shares
  *     between operations are stable across runs in a way absolute times are
  *     not, so the shares are the output; the totals are context.
  *   - JIT warm-up is paid before measuring, by solving the same problem once
  *     and discarding the result.
  */
object KernelSplit:

  /** Any backend whose vectors are plain arrays -- the two CPU ones. */
  type ArrayKernels = Kernels { type Vec = Array[Double]; type Mat = SparseMatrix }

  /** Counts and wall clock per operation, wrapped around a real backend.
    *
    * Written against a refinement rather than against `Kernels` generically:
    * the trait's `Vec` and `Mat` are abstract type members, so a fully generic
    * decorator has to thread path-dependent types through every signature to say
    * nothing this needs to say. Pinning them to `Array[Double]` covers both CPU
    * backends and would not cover a device one, which is the right limit for a
    * tool that measures host wall clock.
    *
    * One decorator for both, so the two runs are comparable: the timing overhead
    * is charged identically rather than by a separate harness per backend.
    */
  final class Instrumented(inner: ArrayKernels) extends Kernels:
    type Vec = Array[Double]
    type Mat = SparseMatrix

    private val names   = IndexedSeq("spmv", "axpby", "scale", "copy", "dot", "squaredNorm",
                                     "primalStep", "dualStep", "normsAndDot")
    private val nanos   = Array.fill(names.length)(0L)
    private val calls   = Array.fill(names.length)(0L)

    private inline def timed[A](op: Int)(inline body: => A): A =
      val t0 = System.nanoTime()
      val r  = body
      nanos(op) += System.nanoTime() - t0
      calls(op) += 1
      r

    def capabilities: KernelCapabilities = inner.capabilities
    def allocate(n: Int): Array[Double]  = inner.allocate(n)
    def upload(d: Array[Double]): Array[Double] = inner.upload(d)
    def download(v: Array[Double], into: Array[Double]): Unit = inner.download(v, into)
    def uploadMatrix(m: SparseMatrix): SparseMatrix = inner.uploadMatrix(m)
    def length(v: Array[Double]): Int = inner.length(v)
    def close(): Unit = inner.close()

    def spmv(a: SparseMatrix, x: Array[Double], out: Array[Double]): Unit =
      timed(0)(inner.spmv(a, x, out))
    def axpby(al: Double, x: Array[Double], be: Double, y: Array[Double], o: Array[Double]): Unit =
      timed(1)(inner.axpby(al, x, be, y, o))
    def scale(al: Double, x: Array[Double], o: Array[Double]): Unit =
      timed(2)(inner.scale(al, x, o))
    def copy(s: Array[Double], d: Array[Double]): Unit = timed(3)(inner.copy(s, d))
    def dot(x: Array[Double], y: Array[Double]): Double = timed(4)(inner.dot(x, y))
    def squaredNorm(x: Array[Double]): Double = timed(5)(inner.squaredNorm(x))
    def primalStep(x: Array[Double], k: Array[Double], c: Array[Double], lo: Array[Double],
                   hi: Array[Double], tau: Double, o: Array[Double]): Unit =
      timed(6)(inner.primalStep(x, k, c, lo, hi, tau, o))
    def dualStep(y: Array[Double], kx: Array[Double], r: Array[Double], sigma: Double,
                 nEq: Int, o: Array[Double]): Unit =
      timed(7)(inner.dualStep(y, kx, r, sigma, nEq, o))
    // Prima 0.3.0 (oluies/prima#50): two squared norms and a dot product from one call, which
    // `Pdhg` now makes where it used to call `squaredNorm` twice and `dot` once. One loop in
    // `ScalaKernels`; `VectorKernels` still sums one of the three in a pass of its own.
    //
    // A run pins one Prima, so this row cannot say what the fusion saved: that needs the same
    // network on both versions, on one machine. On `scigrid-de` that is 805 ms here against
    // 1,484 ms in `squaredNorm` and `dot` on 0.2.0. Comparing two CI runs instead compares two
    // runners as well, and `axpby` moved 3.6x between the two that bracket the bump.
    def squaredNormsAndDot(x: Array[Double], y: Array[Double], z: Array[Double],
                           out: Array[Double]): Unit =
      timed(8)(inner.squaredNormsAndDot(x, y, z, out))

    /** Discard what the warm-up recorded, keeping the compiled state it left. */
    def reset(): Unit =
      java.util.Arrays.fill(nanos, 0L)
      java.util.Arrays.fill(calls, 0L)

    /** Line-search trials, which is not the iteration count.
      *
      * `Pdhg.step` calls `primalStep` inside `while !accepted do trials += 1`,
      * so a rejected step costs another call. This was printed as `iterations`
      * and used as the normalisation basis, which is wrong twice over: the
      * figure is larger than the iteration count, and the acceptance test turns
      * on `squaredNormsAndDot` -- its sums reassociated by the vector backend --
      * so the rejection *rate* can differ between backends independently of how
      * many iterations either took. `LpSolution` carries the real number.
      */
    def trials: Long = calls(names.indexOf("primalStep"))

    def totalNanos: Long = nanos.sum

    def report(): String =
      val total = nanos.sum.toDouble
      val rows = names.indices
        .sortBy(i => -nanos(i))
        .map { i =>
          val ms    = nanos(i) / 1e6
          val share = if total > 0 then 100.0 * nanos(i) / total else 0.0
          val each  = if calls(i) > 0 then nanos(i).toDouble / calls(i) / 1000.0 else 0.0
          f"  ${names(i)}%-12s ${ms}%10.1f ms  ${share}%5.1f%%  ${calls(i)}%10d calls  ${each}%8.1f us/call"
        }
      // By name. Indexing `nanos(0)` coupled the headline number to `spmv`
      // happening to be first in `names`, so reordering the display would have
      // misreported the split with nothing failing.
      val sparseIndex = names.indexOf("spmv")
      val sparse      = if total > 0 then 100.0 * nanos(sparseIndex) / total else 0.0
      val summary =
        f"%n  sparse ${sparse}%.1f%%, dense ${100.0 - sparse}%.1f%%" +
          f"  (total in kernels: ${total / 1e6}%.1f ms)"
      (rows :+ summary).mkString("\n")

  private def goldens: Path =
    Paths.get(sys.env.getOrElse("NOAIDI_GOLDENS", "reference/goldens"))

  /** One timed solve: wall clock, this thread's CPU time and the whole process's.
    *
    * The thread's CPU time is the solve's when the solve is single-threaded, and unlike wall
    * clock it does not count time spent waiting for a core on a loaded host. It misses the
    * worker threads of `ParallelKernels`, which is what the process's CPU time is for. That
    * one also counts the JIT and GC threads, so it is an upper bound rather than the solve's
    * own figure. Each is read once around the solve, never per kernel call: they cost far more
    * than `nanoTime`, and charged 250,000 times would distort what they measure.
    */
  private final case class Timed(solution: LpSolution, wall: Double, cpu: Double, processCpu: Double)

  private def timed(solve: => LpSolution): Timed =
    val threads = java.lang.management.ManagementFactory.getThreadMXBean
    val os = java.lang.management.ManagementFactory.getOperatingSystemMXBean
      .asInstanceOf[com.sun.management.OperatingSystemMXBean]
    val cpu0  = threads.getCurrentThreadCpuTime
    val proc0 = os.getProcessCpuTime
    val t0    = System.nanoTime()
    val solution = solve
    Timed(solution, (System.nanoTime() - t0) / 1e6, (threads.getCurrentThreadCpuTime - cpu0) / 1e6,
          (os.getProcessCpuTime - proc0) / 1e6)

  /** The lines both paths print after the timings: process CPU, and the solution's bits.
    *
    * `Arrays.hashCode` of a `double[]` hashes `doubleToLongBits` of every element, so equal
    * fingerprints mean the same primal and dual to the last bit, not merely the same objective.
    */
  private def printTail(solution: LpSolution, processCpu: Double): Unit =
    // A typed copy: `Arrays.hashCode` takes an `Array[Double]`, and `IArray`'s own `toArray`
    // is deprecated as unsafe; this is the replacement its deprecation names.
    def bits(v: IArray[Double]): Int =
      val copy: Array[Double] = IArray.genericWrapArray(v).toArray
      java.util.Arrays.hashCode(copy)
    println(f"warm solve process CPU ${processCpu}%.1f ms (every thread, JIT and GC included)")
    println(f"solution fingerprint primal ${bits(solution.primal)}%08x dual ${bits(solution.dual)}%08x")

  /** `ParallelKernels` with `threads` workers, cold solve then timed warm solve. */
  private def timeParallel(problem: LpProblem, params: PdhgParams, threads: Int): Unit =
    val k = ParallelKernels(threads)
    try
      println(s"backend: ${k.capabilities.name} (${k.threads} threads)")
      val coldStart = System.nanoTime()
      Pdhg.solveWith(problem, params, k)
      val cold = (System.nanoTime() - coldStart) / 1e6
      val Timed(solution, wall, cpu, processCpu) = timed(Pdhg.solveWith(problem, params, k))
      println(s"status ${solution.status}, objective ${solution.objectiveValue}")
      println(f"cold solve ${cold}%.1f ms, warm solve ${wall}%.1f ms")
      println(f"warm solve CPU ${cpu}%.1f ms (this thread)")
      printTail(solution, processCpu)
      println(f"iterations ${solution.iterations}%d")
    finally k.close()

  def main(args: Array[String]): Unit =
    val name      = args.headOption.getOrElse("scigrid-de")
    val tolerance = args.lift(1).map(_.toDouble).getOrElse(1e-4)
    // Which backend to attribute. The instrument is the same either way, so the
    // two runs are comparable in a way a separate harness per backend would not
    // be -- the overhead below is charged identically to both.
    val backend = args.lift(2).getOrElse("scala")
    // Which PDHG variant, by `PdhgMethod`'s case name: `Average` (the default) or `Halpern`,
    // opt-in since Prima 0.5.0. Either backend runs either method.
    val method = args.lift(3).map(m => PdhgMethod.valueOf(m.capitalize)).getOrElse(PdhgMethod.Average)

    val schema  = Schema.fromFile(goldens.resolve("schema.json"))
    val network = CsvReader.read(goldens.resolve("networks").resolve(name), schema, name)
    val model   = Lopf.build(network)
    val problem = model.problem
    val params  = PdhgParams(epsAbs = tolerance, epsRel = tolerance, maxIterations = 500_000,
                             method = method)

    println(s"$name: ${problem.numVariables} variables, ${problem.numConstraints} rows, " +
      s"tolerance $tolerance, method $method")

    // What one timed call costs before it has done anything. Measured rather
    // than assumed, because it is charged per call and the operations differ by
    // three orders of magnitude in call cost: on a small network `axpby` runs in
    // tens of nanoseconds, which is the same scale, and its share there is not
    // trustworthy. On `scigrid-de` the cheapest operation is 5.6 us, so the same
    // overhead is under a percent of it.
    val probe = locally {
      var acc = 0L
      var i   = 0
      while i < 1_000_000 do
        val t0 = System.nanoTime(); acc += System.nanoTime() - t0; i += 1
      acc / 1_000_000.0
    }
    println(f"timing overhead: ${probe}%.1f ns per instrumented call")

    // Backend first, then warm up *through the instrument on that backend*.
    //
    // This was wrong and the error was not small. The warm-up used a bare
    // `ScalaKernels` and ran before the backend was chosen, so a `vector` run
    // entered its measured solve with every widened loop never executed, while
    // the `scala` run entered fully compiled -- and every `kernels.*` call site
    // inside `Pdhg` had been profiled monomorphic on the wrong receiver, so the
    // measured run deoptimised and re-profiled. Both effects are charged per
    // call, both fall hardest on the operations being compared, and both push in
    // the direction that understates the vector backend.
    // `ParallelKernels` (Prima 0.4.0) divides the matrix into row blocks, so its `Mat` is not a
    // `SparseMatrix` and `Instrumented` cannot wrap it -- and a per-kernel split means little
    // across threads anyway. It is timed whole instead, on the same lines as the rest.
    if backend.startsWith("parallel-") then
      timeParallel(problem, params, backend.stripPrefix("parallel-").toInt)
      return

    val inner: ArrayKernels = backend match
      case "vector" =>
        require(VectorKernels.isAvailable, "jdk.incubator.vector not resolved; pass --add-modules")
        VectorKernels()
      case "vector-all" =>
        require(VectorKernels.isAvailable, "jdk.incubator.vector not resolved; pass --add-modules")
        VectorKernels.widenEverything()
      case _ => ScalaKernels()
    println(s"backend: ${inner.capabilities.name}")

    val k = Instrumented(inner)

    // Timed, because the obvious explanation for a gap against the 12.7 s NOTES
    // records for this configuration was that the older figure was cold. It is
    // not: cold and warm come out within about 1% of each other here, so
    // whatever produced 12.7 s was a different machine or a different
    // measurement, and this harness cannot reconcile the two. Printed anyway,
    // since a reader comparing the two numbers deserves to know that JIT state
    // was checked and is not the answer.
    val coldStart = System.nanoTime()
    Pdhg.solveWith(problem, params, k)
    val cold = (System.nanoTime() - coldStart) / 1e6
    k.reset()

    // CPU time as well as wall clock, for the whole warm solve -- see `timed`. Machine load
    // swamped the 0.3.0 against 0.3.1 comparison on oluies/prima#38, and CPU time does not
    // count waiting for a core.
    val Timed(solution, wall, cpu, processCpu) = timed(Pdhg.solveWith(problem, params, k))

    try
      println(s"status ${solution.status}, objective ${solution.objectiveValue}")
      println(f"cold solve ${cold}%.1f ms, warm solve ${wall}%.1f ms")
      // Its own line, so the reporter's patterns for the lines around it are untouched.
      println(f"warm solve CPU ${cpu}%.1f ms (this thread)")
      printTail(solution, processCpu)
      // Both, and labelled. The reporter normalises on `iterations`; `trials`
      // is here because a differing rejection rate is itself a result -- it is
      // the reassociated reductions changing which steps the line search
      // accepts.
      println(f"iterations ${solution.iterations}%d (line-search trials ${k.trials}%d)")
      // Both quantities, and their ratio. Every share below is a share of the
      // kernel total, and how much of the solve that total *is* has to be stated
      // rather than assumed -- it is the difference between a claim about the
      // solve and a claim about the nine operations in it.
      val inKernels = k.totalNanos / 1e6
      println(f"wall clock ${wall}%.1f ms, in kernels ${inKernels}%.1f ms " +
        f"(${100.0 * inKernels / wall}%.1f%% of the solve)")
      println(k.report())
    finally k.close()
