package org.noaidi.lopf

import io.github.oluies.prima.{LpSolution, Pdhg, PdhgParams, SolveStatus}

/** `ParallelPdhg` solves to the same bits as `Pdhg.Solver`, through `Lopf` and `Sclopf`.
  *
  * Prima 0.4.0 holds `ParallelKernels` to the default kernels' bits, and this checks that the
  * adapter does not lose that on the way: same status, iterations and objective, and the same
  * primal and dual to the last bit (`doubleToLongBits`), on networks that exercise different
  * parts of the model, at 1, 2 and 4 threads.
  */
class ParallelPdhgSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-parallel-"

  private val params = Lopf.defaultParams.copy(epsAbs = 1e-6, epsRel = 1e-6, maxIterations = 200_000)

  private def bits(v: IArray[Double]): IndexedSeq[Long] = v.toIndexedSeq.map(java.lang.Double.doubleToLongBits)

  private def assertSameSolve(reference: LpSolution, other: LpSolution, label: String): Unit =
    assertEquals(other.status, reference.status, label)
    assertEquals(other.iterations, reference.iterations, label)
    assertEquals(java.lang.Double.doubleToLongBits(other.objectiveValue),
                 java.lang.Double.doubleToLongBits(reference.objectiveValue), s"$label objective")
    assert(bits(other.primal) == bits(reference.primal), s"$label: primal differs")
    assert(bits(other.dual) == bits(reference.dual), s"$label: dual differs")

  // Dispatch with lines, storage across snapshots, expansion with links, and multiple periods.
  for name <- Seq("ac-dc-dispatch", "storage-cycle", "ac-dc-meshed", "investment-periods") do
    test(s"$name solves to the same bits on 1, 2 and 4 threads") {
      assume(available, "goldens missing")
      val reference = Lopf.solve(network(name), Pdhg.Solver(params))
      assertEquals(reference.status, SolveStatus.Optimal, s"${reference.solution}")
      for threads <- Seq(1, 2, 4) do
        assertSameSolve(reference.solution, Lopf.solve(network(name), ParallelPdhg(threads, params)).solution,
                        s"$name, $threads threads")
    }

  test("a security-constrained solve gets the same bits too") {
    assume(available, "goldens missing")
    val reference = Sclopf.solve(network("sclopf-triangle"), None, Pdhg.Solver(params))
    assertSameSolve(reference.solution,
                    Sclopf.solve(network("sclopf-triangle"), None, ParallelPdhg(2, params)).solution,
                    "sclopf-triangle, 2 threads")
  }

  test("it names its thread count, and refuses none") {
    assertEquals(ParallelPdhg(3).name, "prima-pdhg-parallel-3")
    intercept[IllegalArgumentException](ParallelPdhg(0))
  }
