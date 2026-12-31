package org.noaidi.lopf

import java.nio.file.{Files, Path}
import io.github.oluies.prima.{BnbParams, MilpStatus, PdhgParams, SolveStatus}
import org.noaidi.network.{CsvReader, Network}

/** Inputs that turn into NaN on the way to the LP, held to PyPSA 1.4.0's answer (#185, #186).
  *
  * Both used to crash `Lopf.build` with an anonymous "[NaN, NaN]" from the LP builder, naming
  * no component, attribute or snapshot, on networks PyPSA solves. What PyPSA does with each
  * was measured rather than assumed, and is what these assert:
  *
  *   - A blank cell in `loads-p_set.csv` is read as NaN, and PyPSA's bus balance sums the
  *     one-ports with NaN skipped, so that load counts as zero at that snapshot.
  *   - `p_nom = inf` under the default `p_min_pu = 0` makes the lower limit `inf * 0 = NaN`.
  *     PyPSA writes a fixed unit's limits as rows, and linopy drops a row whose right-hand side
  *     is NaN, so that side is '''unbounded''' -- not zero, as the issue first assumed.
  *
  * Each expected objective is PyPSA's for the same network, solved with HiGHS.
  */
class NanInputSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-nan-"

  private val params = Lopf.defaultParams.copy(epsAbs = 1e-9, epsRel = 1e-9, maxIterations = 500_000)

  private def networkOf(name: String, files: (String, String)*): Network =
    val dir: Path = tempDir()
    files.foreach((file, content) => Files.writeString(dir.resolve(file), content))
    CsvReader.read(dir, schema, name)

  private val bus = "buses.csv" -> "name,v_nom,carrier\nb,110.0,AC\n"

  /** Two snapshots, one generator, and a load whose second cell is blank. */
  private def blankLoad: Network =
    networkOf(
      "blank-load",
      bus,
      "snapshots.csv"   -> ",snapshot\n0,0\n1,1\n",
      "generators.csv"  -> "name,bus,p_nom,marginal_cost\ng,b,200.0,10.0\n",
      "loads.csv"       -> "name,bus\nL,b\n",
      "loads-p_set.csv" -> "snapshot,L\n0,100.0\n1,\n",
    )

  test("a blank load cell counts as no load at that snapshot, as in PyPSA") {
    assume(available, "goldens missing")
    val result = Lopf.solve(blankLoad, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    // 100 MW at 10 at snapshot 0, nothing at snapshot 1.
    assertEqualsDouble(result.objective, 1000.0, 1e-4, s"${result.solution}")
  }

  test("unit commitment reads a blank load cell the same way") {
    assume(available, "goldens missing")
    val result = UnitCommitment.solve(blankLoad, BnbParams(lp = params))
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 1000.0, 1e-4, s"${result.solution}")
  }

  test("a fixed generator with p_nom = inf solves, as in PyPSA") {
    assume(available, "goldens missing")
    val n = networkOf(
      "infinite-backstop",
      bus,
      "snapshots.csv"  -> ",snapshot\n0,0\n",
      "generators.csv" -> "name,bus,p_nom,marginal_cost\nbackstop,b,inf,1000.0\ng,b,50.0,10.0\n",
      "loads.csv"      -> "name,bus,p_set\nL,b,80.0\n",
    )
    val result = Lopf.solve(n, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    // g's 50 MW at 10, and the backstop's 30 at 1000.
    assertEqualsDouble(result.objective, 30500.0, 1e-3, s"${result.solution}")
  }

  test("a fixed store with e_nom = inf solves, as in PyPSA") {
    assume(available, "goldens missing")
    val n = networkOf(
      "infinite-store",
      bus,
      "snapshots.csv"  -> ",snapshot\n0,0\n1,1\n",
      "generators.csv" -> "name,bus,p_nom,marginal_cost\ng,b,200.0,10.0\n",
      "stores.csv"     -> "name,bus,e_nom,e_cyclic\ns,b,inf,True\n",
      "loads.csv"      -> "name,bus,p_set\nL,b,50.0\n",
    )
    val result = Lopf.solve(n, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 1000.0, 1e-4, s"${result.solution}")
  }

  test("a committable unit with p_nom = inf is refused by name") {
    assume(available, "goldens missing")
    // Its limits are coefficients on its status variable, not bounds, and an infinite one is
    // not a coefficient. PyPSA 1.4.0 has no answer for it either: it returns `ok` with
    // condition `unknown`, an objective of 0 and the 50 MW load unmet. Refused by name.
    val n = networkOf(
      "infinite-committable",
      bus,
      "snapshots.csv"  -> ",snapshot\n0,0\n",
      "generators.csv" -> "name,bus,p_nom,marginal_cost,committable\nu,b,inf,10.0,True\n",
      "loads.csv"      -> "name,bus,p_set\nL,b,50.0\n",
    )
    val failure = intercept[UnitCommitment.UnsupportedNetwork](UnitCommitment.solve(n, BnbParams(lp = params)))
    assert(failure.getMessage.contains("'u'") && failure.getMessage.contains("p_nom"), failure.getMessage)
  }
