package org.noaidi.lopf

import java.nio.file.Files
import io.github.oluies.prima.{Pdhg, SolveStatus}

/** Capacity in whole modules, `{p,s,e}_nom_mod`, against PyPSA.
  *
  * The `modular-capacity` golden builds a wind unit in 50 MW modules, a line in 40 MW ones and a
  * store in 25 MWh ones. PyPSA, solving the mixed-integer problem with HiGHS, builds 4, 5 and 3
  * of them for 7,085; the relaxation would build 208.3, 187.5 and 77.5 for 6,660.83. This port
  * solves it with Prima's branch-and-bound. Until it did, the module sizes were refused.
  */
class ModularCapacitySuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-modular-"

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

  test("the objective, the module counts, the dispatch and the prices match PyPSA's") {
    assume(available, "goldens missing")
    val expected = results("modular-capacity")
    assert(!expected.obj.contains("error"), s"golden solve failed: ${expected.obj.get("error")}")
    val target = expected("objective").num
    assertEqualsDouble(target, 7085.0, 1e-3, "the golden is not the fixture this test was written for")

    val n      = network("modular-capacity")
    val result = solved(n)
    assertEqualsDouble(result.objective, target, 1e-6 * target, s"against PyPSA's $target")
    val nominal = expected("nominal_opt")
    assertEqualsDouble(result.capacity("Generator", "wind"), nominal("Generator")("wind").num, 1e-5)
    assertEqualsDouble(result.capacity("Line", "AB"), nominal("Line")("AB").num, 1e-5)
    assertEqualsDouble(result.capacity("Store", "st"), nominal("Store")("st").num, 1e-5)
    n.snapshots.indices.foreach { t =>
      Seq("wind", "gasB").foreach { g =>
        assertEqualsDouble(result.dispatch("Generator", g, t), frameValue(expected("generator_p"), t, g),
          1e-4, s"$g at snapshot $t")
      }
      assertEqualsDouble(result.dispatch("Line", "AB", t), frameValue(expected("line_p0"), t, "AB"),
        1e-4, s"line at snapshot $t")
      assertEqualsDouble(result.dispatch("Store", "st", t), frameValue(expected("store_p"), t, "st"),
        1e-4, s"store at snapshot $t")
      // A mixed-integer solve has no duals; linopy records 0, and so does this.
      Seq("A", "B").foreach { bus =>
        assertEqualsDouble(result.marginalPrice(bus, t), frameValue(expected("bus_marginal_price"), t, bus),
          1e-9, s"price at $bus, snapshot $t")
      }
    }
  }

  test("every capacity is a whole number of its modules") {
    assume(available, "goldens missing")
    val result = solved(network("modular-capacity"))
    Seq(("Generator", "wind", 50.0, 4), ("Line", "AB", 40.0, 5), ("Store", "st", 25.0, 3)).foreach {
      case (component, id, size, modules) =>
        assertEqualsDouble(result.capacity(component, id), size * modules, 1e-5, s"$component $id")
    }
  }

  test("without the module sizes the network is PyPSA's relaxed answer") {
    assume(available, "goldens missing")
    // 6,660.83, measured with PyPSA when the golden was made: the rounding costs 424.17.
    val relaxed = mutateAll("modular-capacity",
      "generators.csv" -> (setColumn(_, "p_nom_mod", "")),
      "lines.csv"      -> (setColumn(_, "s_nom_mod", "")),
      "stores.csv"     -> (setColumn(_, "e_nom_mod", "")))
    val result = Lopf.solve(relaxed, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 6660.8333, 1e-3)
  }

  test("a module count on a multi-period network, as PyPSA builds it") {
    assume(available, "goldens missing")
    // `investment-periods-expansion` with `wind` in 7 MW modules: PyPSA builds 56 MW, eight
    // modules, where the continuous answer is 60, and pays 16,495 against 16,275. A size of 10
    // would leave the answer where it was, which is why the test uses 7.
    val n = mutate("investment-periods-expansion", "generators.csv",
                   setColumn(_, "p_nom_mod", (id, c) => if id == "wind" then "7.0" else c))
    val result = solved(n)
    assertEqualsDouble(result.capacity("Generator", "wind"), 56.0, 1e-5)
    assertEqualsDouble(result.objective, 16495.0, 1e-3)
  }

  test("a larger modular network reaches PyPSA's optimum at 1e-6") {
    assume(available, "goldens missing")
    // `ac-dc-meshed` with every generator in 100 MW modules: 457 rows, 6 integers. Before Prima
    // 0.7.1 branch-and-bound gave up nodes on it and missed the optimum (oluies/prima#104); at
    // 1e-9 it ran for minutes. PyPSA with HiGHS: -3,433,906.84, with wind 4,100 / 1,500 / 1,700
    // MW and gas 0 / 300 / 700. 1e-6 rather than looser: at 1e-4 the point called optimal breaks
    // a row by 0.2 MW and HiGHS finds its modules infeasible.
    val n = mutate("ac-dc-meshed", "generators.csv", text => {
      val lines = text.linesIterator.toList
      (lines.head + ",p_nom_mod") :: lines.tail.map(_ + ",100.0") mkString "\n"
    })
    val result = Lopf.solve(n, Lopf.defaultParams.copy(epsAbs = 1e-6, epsRel = 1e-6, maxIterations = 200_000))
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, -3433906.84, 1e-5 * 3433906.84, s"${result.solution}")
    Seq("Manchester Wind" -> 4100.0, "Norway Wind" -> 1500.0, "Frankfurt Wind" -> 1700.0,
        "Manchester Gas" -> 0.0, "Norway Gas" -> 300.0, "Frankfurt Gas" -> 700.0).foreach { (g, mw) =>
      assertEqualsDouble(result.capacity("Generator", g), mw, 1e-4, g)
    }
  }

  test("a solve naming an LpSolver is refused, since branch-and-bound is Prima's") {
    assume(available, "goldens missing")
    val failure = intercept[Lopf.UnsupportedNetwork](
      Lopf.solve(network("modular-capacity"), Lopf.Families.none, Pdhg.Solver(params)))
    assert(failure.getMessage.contains("mixed-integer"), failure.getMessage)
  }

  test("a secure dispatch over modular capacity is refused rather than relaxed") {
    assume(available, "goldens missing")
    val failure = intercept[Lopf.UnsupportedNetwork](Sclopf.build(network("modular-capacity")))
    assert(failure.getMessage.contains("modular capacity"), failure.getMessage)
  }
