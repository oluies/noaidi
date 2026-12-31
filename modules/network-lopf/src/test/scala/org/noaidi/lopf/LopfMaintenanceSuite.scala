package org.noaidi.lopf

import java.nio.file.Files
import io.github.oluies.prima.SolveStatus

/** Maintenance scheduled by the LOPF on a fixed generator and a fixed link, against PyPSA.
  *
  * The `lopf-maintenance` golden takes `cheapA` out for two hours and the link A-B for one at
  * half capacity. PyPSA places both at snapshot 2 (and `cheapA` at 3) and pays 21,079.61, against
  * 10,266.86 without. The problem is mixed-integer and solved by branch-and-bound; every price
  * is 0, as linopy has it. `UnitCommitment` has scheduled maintenance since #212; the LOPF
  * refused it until it had the branch-and-bound path modular capacity brought.
  */
class LopfMaintenanceSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-lopf-maintenance-"

  private val params = Lopf.defaultParams.copy(epsAbs = 1e-9, epsRel = 1e-9, maxIterations = 500_000)

  private def results(name: String): ujson.Value =
    ujson.read(Files.readString(goldens.resolve("results").resolve(s"$name.json")))("optimize")

  private def frameValue(frame: ujson.Value, row: Int, column: String): Double =
    val index = frame("columns").arr.indexWhere(_.str == column)
    assert(index >= 0, s"golden frame has no column '$column'")
    frame("values")(row)(index).num

  private def solved(network: org.noaidi.network.Network): LopfResult =
    val result = Lopf.solve(network, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    result

  test("the objective, the outages, the dispatch and the flows match PyPSA's") {
    assume(available, "goldens missing")
    val expected = results("lopf-maintenance")
    assert(!expected.obj.contains("error"), s"golden solve failed: ${expected.obj.get("error")}")
    val target = expected("objective").num
    assertEqualsDouble(target, 21079.6122, 1e-3, "the golden is not the fixture this test was written for")

    val n      = network("lopf-maintenance")
    val result = solved(n)
    assertEqualsDouble(result.objective, target, 1e-6 * target, s"against PyPSA's $target")
    n.snapshots.indices.foreach { t =>
      assertEqualsDouble(result.inMaintenance("Generator", "cheapA", t),
        frameValue(expected("generator_maintenance"), t, "cheapA"), 1e-6, s"cheapA out at $t")
      assertEqualsDouble(result.inMaintenance("Link", "AB", t),
        frameValue(expected("link_maintenance"), t, "AB"), 1e-6, s"link out at $t")
      Seq("cheapA", "midB", "peakB", "peakA").foreach { g =>
        assertEqualsDouble(result.dispatch("Generator", g, t), frameValue(expected("generator_p"), t, g),
          1e-4, s"$g at snapshot $t")
      }
      assertEqualsDouble(result.dispatch("Link", "AB", t), frameValue(expected("link_p0"), t, "AB"),
        1e-4, s"link at snapshot $t")
    }
  }

  test("an outage takes its fraction off the asset's limit") {
    assume(available, "goldens missing")
    val result = solved(network("lopf-maintenance"))
    // `cheapA` out entirely at 2 and 3; the link at half its 100 MW at 2, carrying nothing.
    Seq(2, 3).foreach(t => assertEqualsDouble(result.dispatch("Generator", "cheapA", t), 0.0, 1e-5))
    assert(result.dispatch("Link", "AB", 2) <= 50.0 + 1e-5)
  }

  test("without maintenance the network is PyPSA's unmaintained answer") {
    assume(available, "goldens missing")
    // 10,266.86, measured with PyPSA when the golden was made.
    val free = mutateAll("lopf-maintenance",
      "generators.csv" -> (setColumn(_, "maintainable", "False")),
      "links.csv"      -> (setColumn(_, "maintainable", "False")))
    assertEqualsDouble(solved(free).objective, 10266.8571, 1e-3)
  }

  test("an extendable maintainable asset is refused, and so is a multi-period network") {
    assume(available, "goldens missing")
    val extendable = mutate("lopf-maintenance", "generators.csv",
      setColumn(_, "p_nom_extendable", (id, c) => if id == "cheapA" then "True" else "False"))
    val first = intercept[Lopf.UnsupportedNetwork](Lopf.build(extendable))
    assert(first.getMessage.contains("extendable"), first.getMessage)
    val periods = mutate("investment-periods", "generators.csv", text =>
      setColumn(setColumn(text, "maintainable", (id, _) => if id == "old" then "True" else "False"),
                "maintenance_duration", (id, _) => if id == "old" then "1.0" else "0.0"))
    val second = intercept[Lopf.UnsupportedNetwork](Lopf.build(periods))
    assert(second.getMessage.contains("multi-period"), second.getMessage)
  }
