package org.noaidi.lopf

import java.nio.file.Files
import io.github.oluies.prima.{BnbParams, MilpStatus, PdhgParams, SolveStatus}
import org.noaidi.network.{CsvReader, Network}

/** Each bus balances on its own: the bus balance takes only that bus's entities (#188).
  *
  * #174 and #175 replaced a per-(snapshot, bus) scan with entities grouped by bus once. Every
  * network `UnitCommitmentSuite` solved had one bus, and its two-bus one carries a line that
  * `reject` refuses before the balance is built, so nothing would have noticed the grouping
  * going wrong -- every unit landing on every bus, say, or a bus with no entry falling back to
  * all of them.
  *
  * Two buses with no branch between them: a cheap unit and 30 MW on one, a dear unit and 40 MW
  * on the other. Each bus has to be served by its own unit, so the cheap one cannot cover the
  * dear one's load, and the objective is 30 x 10 + 40 x 50 = 2,300. A balance that saw both
  * units at both buses makes `a + b` equal both 30 and 40, which is infeasible. A separate
  * case adds a bus with a load and no unit, which has to come out infeasible.
  */
class BusBalanceSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-buses-"

  private val params = Lopf.defaultParams.copy(epsAbs = 1e-9, epsRel = 1e-9, maxIterations = 500_000)

  private def twoIslands(committable: Boolean): Network =
    val dir = tempDir()
    Files.writeString(dir.resolve("buses.csv"), "name,v_nom,carrier\nA,110.0,AC\nB,110.0,AC\n")
    Files.writeString(dir.resolve("snapshots.csv"), ",snapshot\n0,0\n1,1\n")
    Files.writeString(
      dir.resolve("generators.csv"),
      "name,bus,p_nom,marginal_cost,committable\n" +
        s"a,A,100.0,10.0,$committable\n" +
        s"b,B,100.0,50.0,$committable\n",
    )
    Files.writeString(dir.resolve("loads.csv"), "name,bus,p_set\nloadA,A,30.0\nloadB,B,40.0\n")
    CsvReader.read(dir, schema, "two-islands")

  test("LOPF serves each bus from its own units") {
    assume(available, "goldens missing")
    val result = Lopf.solve(twoIslands(committable = false), params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    (0 until 2).foreach { t =>
      assertEqualsDouble(result.dispatch("Generator", "a", t), 30.0, 1e-5, s"a at snapshot $t")
      assertEqualsDouble(result.dispatch("Generator", "b", t), 40.0, 1e-5, s"b at snapshot $t")
    }
    assertEqualsDouble(result.objective, 2 * 2300.0, 1e-3, s"${result.solution}")
  }

  test("unit commitment serves each bus from its own units") {
    assume(available, "goldens missing")
    val result = UnitCommitment.solve(twoIslands(committable = true), BnbParams(lp = params))
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    (0 until 2).foreach { t =>
      assertEqualsDouble(result.output("a", t), 30.0, 1e-5, s"a at snapshot $t")
      assertEqualsDouble(result.output("b", t), 40.0, 1e-5, s"b at snapshot $t")
    }
    assertEqualsDouble(result.objective, 2 * 2300.0, 1e-3, s"${result.solution}")
  }

  test("a bus with load and no unit is not served by another bus's units") {
    assume(available, "goldens missing")
    // A second island, C, with a load and nothing to meet it, which is infeasible. A balance
    // that fell back to every unit for a bus with no entry of its own would put `a` in C's row
    // too. C's load equals A's on purpose: with any other value the two rows would ask `a` for
    // two different outputs and that mistake would be infeasible as well, so this case could
    // not tell it from the right answer. At 30 MW each it solves, `Optimal`, with `a` serving
    // both -- which is what this refuses to let pass.
    val dir = tempDir()
    Files.writeString(dir.resolve("buses.csv"), "name,v_nom,carrier\nA,110.0,AC\nC,110.0,AC\n")
    Files.writeString(dir.resolve("snapshots.csv"), ",snapshot\n0,0\n")
    Files.writeString(dir.resolve("generators.csv"), "name,bus,p_nom,marginal_cost\na,A,100.0,10.0\n")
    Files.writeString(dir.resolve("loads.csv"), "name,bus,p_set\nloadA,A,30.0\nloadC,C,30.0\n")
    val result = Lopf.solve(CsvReader.read(dir, schema, "stranded-load"), params)
    assertNotEquals(result.status, SolveStatus.Optimal, s"C has no unit, yet: ${result.solution}")
  }
