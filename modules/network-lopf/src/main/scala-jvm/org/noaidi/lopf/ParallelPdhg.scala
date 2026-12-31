package org.noaidi.lopf

import io.github.oluies.prima.{LpProblem, LpSolution, LpSolver, Pdhg, PdhgParams}
import io.github.oluies.prima.kernels.ParallelKernels

/** Prima's PDHG on `ParallelKernels`: the solver to hand `Lopf.solve` or `Sclopf.solve` for one
  * large solve at a time.
  *
  * {{{
  * Lopf.solve(network, ParallelPdhg(4))
  * }}}
  *
  * The same solve as `Pdhg.Solver`, which runs `Pdhg.solveWith` on a fresh `ScalaKernels` and
  * closes it; this runs it on a fresh `ParallelKernels(threads)` and closes that. Prima 0.4.0
  * holds the two to the same bits, and on `scigrid-de` they are: objective, iterations and the
  * full primal and dual agree across 2, 4 and 6 threads (oluies/prima#38).
  *
  * ==When it helps==
  *
  * On `scigrid-de` (60,552 columns), with 6 performance cores: 1.6x faster in wall clock at 2
  * threads and 2.4x at 4, for 1.2x and 1.5x the CPU time. 6 threads bought almost nothing over 4
  * for 2.1x the CPU: the workers spin while they wait, so threads beyond what the problem can use
  * burn a core each. On a small network the threads cost more than they save.
  *
  * ==When it does not==
  *
  * Several solves at once. Each solve's workers spin on their own cores, so solves running
  * side by side -- a scenario sweep, a `ZStream` fan-out -- fight for the same cores, and Prima
  * measured up to twice as slow as single-threaded with four at once. Keep this for one solve
  * at a time, and keep `threads` at or below the cores that solve can have to itself.
  *
  * Opt-in on purpose: nothing in noaidi uses it by default.
  */
final class ParallelPdhg(val threads: Int, params: PdhgParams = Lopf.defaultParams) extends LpSolver:
  require(threads >= 1, s"ParallelPdhg needs at least one thread, got $threads")

  val name: String = s"prima-pdhg-parallel-$threads"

  def solve(problem: LpProblem): LpSolution =
    // A fresh backend per solve, as `Pdhg.solve` makes a fresh `ScalaKernels`: its workers and
    // the divided matrix belong to this problem, and `close` stops the workers rather than
    // leaving them spinning after the solve returns.
    val kernels = ParallelKernels(threads)
    try Pdhg.solveWith(problem, params, kernels)
    finally kernels.close()
