package org.noaidi.lopf

import java.nio.file.Files
import io.github.oluies.prima.{PdhgParams, SolveStatus}

/** Assets that enter service partway through the horizon, against PyPSA.
  *
  * The `staged-build` golden has two investment periods. Line AC is built in 2040 and closes
  * the triangle A-B-C then and only then, so the Kirchhoff basis differs between the periods.
  * `newC`, also built in 2040, is ramp-limited to 30 MW a snapshot and enters at 65 MW, since
  * PyPSA masks every ramp row at the start of a period. PyPSA pays 13,450. Both were refused
  * until each row family followed PyPSA's rule for an asset that is not there all along.
  */
class StagedBuildSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-staged-build-"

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

  test("the objective, the dispatch, the flows and the prices match PyPSA's") {
    assume(available, "goldens missing")
    val expected = results("staged-build")
    assert(!expected.obj.contains("error"), s"golden solve failed: ${expected.obj.get("error")}")
    val target = expected("objective").num
    assertEqualsDouble(target, 13450.0, 1e-3, "the golden is not the fixture this test was written for")

    val n      = network("staged-build")
    val result = solved(n)
    assertEqualsDouble(result.objective, target, 1e-6 * target, s"against PyPSA's $target")
    n.snapshots.indices.foreach { t =>
      Seq("cheapA", "dearC", "newC").foreach { g =>
        assertEqualsDouble(result.dispatch("Generator", g, t), frameValue(expected("generator_p"), t, g),
          1e-4, s"$g at snapshot $t")
      }
      Seq("AB", "BC", "AC").foreach { l =>
        assertEqualsDouble(result.dispatch("Line", l, t), frameValue(expected("line_p0"), t, l),
          1e-4, s"line $l at snapshot $t")
      }
      Seq("A", "B", "C").foreach { bus =>
        assertEqualsDouble(result.marginalPrice(bus, t), frameValue(expected("bus_marginal_price"), t, bus),
          1e-4, s"price at $bus, snapshot $t")
      }
    }
  }

  test("a unit built in a period enters it freely, then ramps at its limit") {
    assume(available, "goldens missing")
    val result = solved(network("staged-build"))
    // Snapshot 3 opens 2040. `newC` is at 65 there, above the 30 MW a ramp from zero allows,
    // and then rises to 95 at exactly its 30 MW limit.
    assertEqualsDouble(result.dispatch("Generator", "newC", 3), 65.0, 1e-4)
    assertEqualsDouble(result.dispatch("Generator", "newC", 4), 95.0, 1e-4)
  }

  // Each objective below is PyPSA 1.4.0's with HiGHS, `multi_investment_periods=True`.

  test("the staged line's cycle binds in its own period: without it the network is cheaper") {
    assume(available, "goldens missing")
    // 11,400 with no AC at all. In 2040 the cycle divides A's flow by reactance and AC's
    // 60 MW rating binds, which is why a line can make the answer dearer. In 2030 it must
    // impose nothing: a row there would force zero flow along A-B-C.
    val withoutLine = mutate("staged-build", "lines.csv",
      text => text.linesIterator.filterNot(_.startsWith("AC,")).mkString("", "\n", "\n"))
    assertEqualsDouble(solved(withoutLine).objective, 11400.0, 1e-3)
  }

  test("the ramp binds inside the period: without it the network is cheaper") {
    assume(available, "goldens missing")
    val free = mutate("staged-build", "generators.csv", setColumn(_, "ramp_limit_up", ""))
    assertEqualsDouble(solved(free).objective, 13150.0, 1e-3)
  }

  test("a unit active throughout is not ramped across a period boundary either") {
    assume(available, "goldens missing")
    // `cheapA` falls from 170 at the end of 2030 to 85 at the start of 2040. With a
    // `ramp_limit_down` of 0.1, 30 MW, a row across that boundary would forbid it; PyPSA
    // masks the row and still pays 13,450.
    val limited = mutate("staged-build", "generators.csv",
      setColumn(_, "ramp_limit_down", (id, current) => if id == "cheapA" then "0.1" else current))
    assertEqualsDouble(solved(limited).objective, 13450.0, 1e-3)
  }
