package org.noaidi.lopf

import java.nio.file.Files
import io.github.oluies.prima.{PdhgParams, SolveStatus}

/** A non-default `sign` on each one-port the bus balance multiplies it into, against PyPSA (#178).
  *
  * The `signed` golden flips all four: `flex` is a generator with sign -1 (a consumer bidding
  * 20), `inj` a load with sign +1 (an injection), `su` a storage unit and `st` a store each with
  * sign -1. PyPSA pays 4,771.60; with every sign at its default, 4,971.57. Until #178 this port
  * refused a non-default `sign`, and before that it solved as if the default were there.
  */
class SignSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-sign-"

  private val params = Lopf.defaultParams.copy(epsAbs = 1e-9, epsRel = 1e-9, maxIterations = 500_000)

  private def results(name: String): ujson.Value =
    ujson.read(Files.readString(goldens.resolve("results").resolve(s"$name.json")))("optimize")

  private def frameValue(frame: ujson.Value, row: Int, column: String): Double =
    val index = frame("columns").arr.indexWhere(_.str == column)
    assert(index >= 0, s"golden frame has no column '$column'")
    frame("values")(row)(index).num

  test("the objective, the dispatch and the prices match PyPSA's") {
    assume(available, "goldens missing")
    val expected = results("signed")
    assert(!expected.obj.contains("error"), s"golden solve failed: ${expected.obj.get("error")}")
    val target = expected("objective").num
    assertEqualsDouble(target, 4771.6, 1e-3, "the golden is not the fixture this test was written for")

    val n      = network("signed")
    val result = Lopf.solve(n, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, target, 1e-6 * target, s"against PyPSA's $target")
    n.snapshots.indices.foreach { t =>
      Seq("g", "flex", "gB").foreach { g =>
        assertEqualsDouble(result.dispatch("Generator", g, t), frameValue(expected("generator_p"), t, g),
          1e-4, s"generator $g at snapshot $t")
      }
      assertEqualsDouble(result.discharging("su", t), frameValue(expected("storage_p_dispatch"), t, "su"),
        1e-4, s"su dispatch at snapshot $t")
      assertEqualsDouble(result.charging("su", t), frameValue(expected("storage_p_store"), t, "su"),
        1e-4, s"su store at snapshot $t")
      assertEqualsDouble(result.stateOfCharge("su", t),
        frameValue(expected("storage_state_of_charge"), t, "su"), 1e-4, s"su state of charge at snapshot $t")
      assertEqualsDouble(result.dispatch("Store", "st", t), frameValue(expected("store_p"), t, "st"),
        1e-4, s"store p at snapshot $t")
      assertEqualsDouble(result.energy("st", t), frameValue(expected("store_e"), t, "st"),
        1e-4, s"store e at snapshot $t")
      Seq("A", "B").foreach { bus =>
        assertEqualsDouble(result.marginalPrice(bus, t), frameValue(expected("bus_marginal_price"), t, bus),
          1e-4, s"price at $bus, snapshot $t")
      }
    }
  }

  test("each flipped sign moves the answer, so none of them is carried by the others") {
    assume(available, "goldens missing")
    // One sign at a time back to its default. Each must change the objective; a balance that
    // dropped any single one would agree with the golden on everything but that one's case.
    val reference = Lopf.solve(network("signed"), params).objective
    val defaults = Seq(
      "generator"    -> ("generators.csv", "1.0"),
      "load"         -> ("loads.csv", "-1.0"),
      "storage unit" -> ("storage_units.csv", "1.0"),
      "store"        -> ("stores.csv", "1.0"),
    )
    defaults.foreach { case (what, (file, sign)) =>
      val result = Lopf.solve(mutate("signed", file, setColumn(_, "sign", sign)), params)
      assertEquals(result.status, SolveStatus.Optimal, s"$what: ${result.solution}")
      assert(math.abs(result.objective - reference) > 1.0,
        s"the $what's default sign left the objective at ${result.objective}")
    }
  }

  test("with every sign at its default the network is PyPSA's default answer") {
    assume(available, "goldens missing")
    // 4,971.57, measured with PyPSA when the golden was made.
    val defaults = mutateAll("signed",
                             "generators.csv"    -> (setColumn(_, "sign", "1.0")),
                             "loads.csv"         -> (setColumn(_, "sign", "-1.0")),
                             "storage_units.csv" -> (setColumn(_, "sign", "1.0")),
                             "stores.csv"        -> (setColumn(_, "sign", "1.0")))
    val result = Lopf.solve(defaults, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 4971.574074, 1e-3, s"${result.solution}")
  }
