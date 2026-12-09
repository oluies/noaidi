package org.noaidi.prima
package validation

import java.util.zip.GZIPInputStream

import scala.io.Source
import scala.util.Using

import org.noaidi.prima.mps.MpsReader

/** Prima on a real energy-system LP: the IEA-ETSAP TIMES demo12 model.
  *
  * Every other instance here is a ladder rung or a Netlib classic. This one is a
  * model someone actually built: 3,233 rows from TIMES's own equations, with 408
  * singleton rows and 12 columns that presolve fixes. Its objective is checked
  * against the value HiGHS and GAMS/CPLEX agree on to 4e-15 (see
  * `times/demo12/README.md` for where it comes from and its licence).
  *
  * The dual is checked as well as the objective, and that is why this exists.
  * Solved through presolve, demo12 once came back Optimal with the objective right
  * to 2.6e-10 and a dual that was not a dual of the original problem: residual 41.7
  * and a dual objective 0.18% low, because `restore` priced the singleton rows that
  * had fixed a column at zero. Netlib missed it for years by checking objectives
  * alone. `PresolveSuite` pins the mechanism on eight small cases; this pins it on
  * the instance that found it.
  */
class TimesDemo12Suite extends munit.FunSuite:

  // About 20 s locally at this tolerance, so well beyond munit's 30 s default on a
  // slow runner.
  override def munitTimeout = scala.concurrent.duration.Duration(600, "s")

  private val reference = 2.3960685737007916e7

  private lazy val problem: LpProblem =
    val stream = getClass.getResourceAsStream("/times/demo12/demo12.mps.gz")
    assert(stream != null, "times/demo12/demo12.mps.gz is missing from the test resources")
    Using.resource(Source.fromInputStream(GZIPInputStream(stream), "UTF-8")) { source =>
      MpsReader.fromLines(source.getLines(), "demo12").problem
    }

  test("demo12 solves through presolve to the reference optimum with a dual of the original") {
    val presolved = Presolve(problem)
    assertEquals(presolved.provenStatus, None, s"presolve claimed a status: ${presolved.stats}")
    val params =
      PdhgParams(epsAbs = 1e-8, epsRel = 1e-8, maxIterations = 2_000_000, timeLimitMillis = Some(300_000L))
    val solution = presolved.restore(Pdhg.solve(presolved.reduced, params))

    assertEquals(solution.status, SolveStatus.Optimal, s"$solution")
    assertEqualsDouble(
      solution.objectiveValue,
      reference,
      1e-7 * reference,
      s"objective against the HiGHS/CPLEX reference (presolve ${presolved.stats})",
    )

    // A `>=` row's dual must not be negative. `Kkt.evaluate` does not re-check the
    // cone, so this is the only place a wrong sign would show.
    val wrongSign = (problem.numEqualities until problem.numConstraints).filter(r => solution.dual(r) < -1e-9)
    assert(wrongSign.isEmpty, s"${wrongSign.size} >= rows carry a negative dual, first ${wrongSign.take(5)}")

    val ktY = problem.constraintMatrix.transpose.multiply(solution.dual)
    val worstReducedCost = (0 until problem.numVariables)
      .map(i => math.abs(solution.reducedCosts(i) - (problem.objective(i) - ktY(i))))
      .max
    assert(worstReducedCost <= 1e-6, s"reduced costs are not c - K'y: worst $worstReducedCost")

    // The check that failed: the pair must be optimal for the ORIGINAL problem, the
    // dual side included, not merely for the reduced one.
    val convergence =
      Kkt.convergence(solution.kkt, Kkt.norm2(problem.rhsRaw), Kkt.norm2(problem.objectiveRaw), 1e-6, 1e-6)
    assert(convergence.converged, s"restored pair is not optimal for the original: ${solution.kkt}")
  }
