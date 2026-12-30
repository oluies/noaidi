package org.noaidi.lopf

import java.nio.file.Files
import io.github.oluies.prima.{PdhgParams, SolveStatus}

/** A fixed capacity on an extendable asset, `{p,s,e}_nom_set`, against PyPSA (#182).
  *
  * `define_fixed_nominal_constraints` pins an extendable asset's capacity variable to a finite
  * `_set`. The `nominal-set` golden carries one per kind of nominal -- a generator's `p_nom_set`,
  * a line's `s_nom_set`, a store's `e_nom_set` -- each away from what the optimiser would
  * choose, so each binds: PyPSA builds exactly 100, 60 and 30 for 26,160, where without the sets
  * it builds 288.9, nothing and 132.2 for 6,042.22. Until #182 this port refused the attribute,
  * and before that it ignored it and returned the second answer for the first network.
  */
class NominalSetSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-nominal-set-"

  private val params = Lopf.defaultParams.copy(epsAbs = 1e-9, epsRel = 1e-9, maxIterations = 500_000)

  private def results(name: String): ujson.Value =
    ujson.read(Files.readString(goldens.resolve("results").resolve(s"$name.json")))("optimize")

  test("the objective and every capacity match PyPSA's") {
    assume(available, "goldens missing")
    val expected = results("nominal-set")
    assert(!expected.obj.contains("error"), s"golden solve failed: ${expected.obj.get("error")}")
    val target = expected("objective").num
    assertEqualsDouble(target, 26160.0, 1e-6, "the golden is not the fixture this test was written for")

    val result = Lopf.solve(network("nominal-set"), params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, target, 1e-6 * target, s"against PyPSA's $target")
    expected("nominal_opt").obj.foreach { (component, built) =>
      built.obj.foreach { (id, capacity) =>
        assertEqualsDouble(result.capacity(component, id), capacity.num, 1e-4,
          s"capacity of $component '$id'")
      }
    }
    // Named as well as swept: each at its set, which is not where it would go on its own.
    assertEqualsDouble(result.capacity("Generator", "wind"), 100.0, 1e-6, "wind at p_nom_set")
    assertEqualsDouble(result.capacity("Line", "AB"), 60.0, 1e-6, "the line at s_nom_set")
    assertEqualsDouble(result.capacity("Store", "bat"), 30.0, 1e-6, "the store at e_nom_set")
  }

  test("without the sets the same network is the free optimum, so the sets are what bind") {
    assume(available, "goldens missing")
    // Each `_set` blanked, which reads as NaN, the default. PyPSA's answer for that network is
    // 6,042.22, measured when the golden was made. Only the objective and that wind is built
    // past its set are asserted: the free network's capacities are not recorded by a probe.
    val free = mutateAll("nominal-set",
                         "generators.csv" -> (setColumn(_, "p_nom_set", "")),
                         "lines.csv"      -> (setColumn(_, "s_nom_set", "")),
                         "stores.csv"     -> (setColumn(_, "e_nom_set", "")))
    val result = Lopf.solve(free, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 6042.2222, 1e-3, s"${result.solution}")
    assert(result.capacity("Generator", "wind") > 100.5,
      s"free, wind should build past its set of 100: ${result.capacity("Generator", "wind")}")
  }
