package org.noaidi.lopf

import java.nio.file.Files
import io.github.oluies.prima.{PdhgParams, SolveStatus}

/** Per-bus capacity limits by carrier, `nom_min_<carrier>`/`nom_max_<carrier>` on buses, against
  * PyPSA (#187).
  *
  * The `bus-carrier-limits` golden caps wind at A at 50 and the store's `e_nom` at A at 30,
  * forces 20 MW of gas at A, and puts a gas cap on B where nothing of that carrier is
  * extendable. PyPSA pays 4,066.67, against 2,795 without the columns. The period-scoped form
  * is checked on `growth-limit`, whose wind units are built in three different periods. Until
  * #187 this port refused the columns, and before that it ignored them.
  */
class BusCarrierLimitSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-bus-carrier-"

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

  test("the objective, the capacities, the dispatch and the prices match PyPSA's") {
    assume(available, "goldens missing")
    val expected = results("bus-carrier-limits")
    assert(!expected.obj.contains("error"), s"golden solve failed: ${expected.obj.get("error")}")
    val target = expected("objective").num
    assertEqualsDouble(target, 4066.6667, 1e-3, "the golden is not the fixture this test was written for")

    val n      = network("bus-carrier-limits")
    val result = solved(n)
    assertEqualsDouble(result.objective, target, 1e-6 * target, s"against PyPSA's $target")
    val nominal = expected("nominal_opt")
    Seq("windA", "windB", "gasA", "gasB").foreach { g =>
      assertEqualsDouble(result.capacity("Generator", g), nominal("Generator")(g).num, 1e-4, s"p_nom_opt of $g")
    }
    assertEqualsDouble(result.capacity("Store", "st"), nominal("Store")("st").num, 1e-4, "e_nom_opt of st")
    n.snapshots.indices.foreach { t =>
      Seq("windA", "windB", "gasA", "gasB").foreach { g =>
        assertEqualsDouble(result.dispatch("Generator", g, t), frameValue(expected("generator_p"), t, g),
          1e-4, s"$g at snapshot $t")
      }
      assertEqualsDouble(result.dispatch("Store", "st", t), frameValue(expected("store_p"), t, "st"),
        1e-4, s"store at snapshot $t")
      Seq("A", "B").foreach { bus =>
        assertEqualsDouble(result.marginalPrice(bus, t), frameValue(expected("bus_marginal_price"), t, bus),
          1e-4, s"price at $bus, snapshot $t")
      }
    }
  }

  test("each limit sits on its bound, a store's e_nom counted with the rest") {
    assume(available, "goldens missing")
    val result = solved(network("bus-carrier-limits"))
    assertEqualsDouble(result.capacity("Generator", "windA"), 50.0, 1e-5, "nom_max_wind at A")
    assertEqualsDouble(result.capacity("Store", "st"), 30.0, 1e-5, "nom_max_battery at A")
    assertEqualsDouble(result.capacity("Generator", "gasA"), 20.0, 1e-5, "nom_min_gas at A")
  }

  test("each binding column moves the answer on its own, and the empty one does not") {
    assume(available, "goldens missing")
    val reference = solved(network("bus-carrier-limits")).objective
    Seq("nom_max_wind", "nom_max_battery", "nom_min_gas").foreach { column =>
      val without = solved(mutate("bus-carrier-limits", "buses.csv", setColumn(_, column, "")))
      assert(math.abs(without.objective - reference) > 1.0,
        s"blanking $column left the objective at ${without.objective}")
    }
    // `nom_max_gas` at B sums nothing: `gasB` is fixed. PyPSA drops the empty row, so even a
    // cap no capacity could meet is no row at all, rather than `0 <= -5`.
    val impossible = solved(mutate("bus-carrier-limits", "buses.csv",
      setColumn(_, "nom_max_gas", (bus, current) => if bus == "B" then "-5.0" else current)))
    assertEqualsDouble(impossible.objective, reference, 1e-6 * reference, "an empty row was built")
  }

  test("without the columns the network is PyPSA's unconstrained answer") {
    assume(available, "goldens missing")
    // 2,795, measured with PyPSA when the golden was made.
    val free = mutate("bus-carrier-limits", "buses.csv", text =>
      Seq("nom_max_wind", "nom_max_battery", "nom_min_gas", "nom_max_gas")
        .foldLeft(text)((t, column) => setColumn(t, column, "")))
    assertEqualsDouble(solved(free).objective, 2795.0, 1e-3)
  }

  test("a column PyPSA skips is skipped: an unknown carrier, or neither min nor max") {
    assume(available, "goldens missing")
    val reference = solved(network("bus-carrier-limits")).objective
    val skipped = mutate("bus-carrier-limits", "buses.csv", text =>
      setColumn(setColumn(text, "nom_max_coal", "1.0"), "nom_cap_wind", "1.0"))
    assertEqualsDouble(solved(skipped).objective, reference, 1e-6 * reference)
  }

  // On `growth-limit`, whose wind units `w2030`, `w2040` and `w2050` are each built in their
  // year with a 30-year life, and which costs 212,750 unconstrained. Each objective is PyPSA
  // 1.4.0's with HiGHS, `multi_investment_periods=True`, on the same edit.
  private def growthWith(column: String, value: String): org.noaidi.network.Network =
    mutate("growth-limit", "buses.csv", setColumn(_, column, value))

  test("a period suffix limits only the assets active in that period") {
    assume(available, "goldens missing")
    // Active in 2040: `w2030` and `w2040`, capped together at 150. `w2050` is not counted.
    val result = solved(growthWith("nom_max_wind_2040", "150.0"))
    assertEqualsDouble(result.objective, 260250.0, 1e-6 * 260250.0, s"${result.solution}")
    assertEqualsDouble(result.capacity("Generator", "w2030") + result.capacity("Generator", "w2040"),
      150.0, 1e-4)
  }

  test("without a suffix every active asset counts, whatever its build year") {
    assume(available, "goldens missing")
    // `filter_by_active_assets(ext_i, None)`: the `active` flag alone, so all three units.
    val result = solved(growthWith("nom_max_wind", "150.0"))
    assertEqualsDouble(result.objective, 284000.0, 1e-6 * 284000.0, s"${result.solution}")
  }

  test("a period the horizon does not declare is skipped, and a suffix that is no year refused") {
    assume(available, "goldens missing")
    val reference = results("growth-limit")("objective").num
    assertEqualsDouble(solved(growthWith("nom_max_wind_2045", "10.0")).objective, reference,
      1e-6 * reference, "a column for 2045 was applied")
    val failure = intercept[Lopf.UnsupportedNetwork](Lopf.build(growthWith("nom_max_wind_x", "10.0")))
    assert(failure.getMessage.contains("nom_max_wind_x"), failure.getMessage)
  }
