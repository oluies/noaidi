package org.noaidi.lopf

import java.nio.file.Files
import io.github.oluies.prima.{PdhgParams, SolveStatus}

/** An optimisable phase shift, `phase_shift_min < phase_shift_max`, against PyPSA.
  *
  * The `phase-shift-optimised` golden runs a line and a phase shifter in parallel from A to C.
  * The line's rating binds, and the shifter's tap goes to its -0.2 degree bound at every
  * snapshot to push more of C's load onto itself: PyPSA pays 26,680.29, against 34,160.27 with
  * the shift held at zero. Until this was built the range was refused.
  */
class PhaseShiftSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-phase-shift-"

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

  private def withRange(low: String, high: String): org.noaidi.network.Network =
    mutate("phase-shift-optimised", "transformers.csv",
           text => setColumn(setColumn(text, "phase_shift_min", low), "phase_shift_max", high))

  test("the objective, the flows, the tap angle and the prices match PyPSA's") {
    assume(available, "goldens missing")
    val expected = results("phase-shift-optimised")
    assert(!expected.obj.contains("error"), s"golden solve failed: ${expected.obj.get("error")}")
    val target = expected("objective").num
    assertEqualsDouble(target, 26680.2866, 1e-3, "the golden is not the fixture this test was written for")

    val n      = network("phase-shift-optimised")
    val result = solved(n)
    assertEqualsDouble(result.objective, target, 1e-6 * target, s"against PyPSA's $target")
    n.snapshots.indices.foreach { t =>
      assertEqualsDouble(result.phaseShift("T", t), frameValue(expected("transformer_phase_shift"), t, "T"),
        1e-5, s"tap angle at snapshot $t")
      assertEqualsDouble(result.dispatch("Line", "L", t), frameValue(expected("line_p0"), t, "L"),
        1e-4, s"line at snapshot $t")
      assertEqualsDouble(result.dispatch("Transformer", "T", t), frameValue(expected("transformer_p0"), t, "T"),
        1e-4, s"shifter at snapshot $t")
      Seq("cheap", "dear").foreach { g =>
        assertEqualsDouble(result.dispatch("Generator", g, t), frameValue(expected("generator_p"), t, g),
          1e-4, s"$g at snapshot $t")
      }
      Seq("A", "C").foreach { bus =>
        assertEqualsDouble(result.marginalPrice(bus, t), frameValue(expected("bus_marginal_price"), t, bus),
          1e-4, s"price at $bus, snapshot $t")
      }
    }
  }

  test("the tap sits on its bound and the line on its rating") {
    assume(available, "goldens missing")
    val result = solved(network("phase-shift-optimised"))
    (0 until 3).foreach { t =>
      assertEqualsDouble(result.phaseShift("T", t), -0.2, 1e-6, s"tap at snapshot $t")
      assertEqualsDouble(result.dispatch("Line", "L", t), 100.0, 1e-5, s"line at snapshot $t")
    }
  }

  // Each objective below is PyPSA 1.4.0's with HiGHS on the same edit of the golden.

  test("with the range closed the shift is the constant, and the answer PyPSA's at zero") {
    assume(available, "goldens missing")
    // `0 < 0` is false, so no variable: the flow divides by reactance alone.
    assertEqualsDouble(solved(withRange("0.0", "0.0")).objective, 34160.2691, 1e-3)
  }

  test("a range wide enough to serve C from A entirely costs only the cheap unit") {
    assume(available, "goldens missing")
    // 10,500: every MWh at 10. How the two paths split it is a face, so only the cost is a point.
    assertEqualsDouble(solved(withRange("-30.0", "30.0")).objective, 10500.0, 1e-3)
  }

  test("an optimised tap enters the voltage-angle limit as a column") {
    assume(available, "goldens missing")
    // `v_ang_max` 0.25 degrees on the shifter: `s + ps · deg2rad / x` within the cap. Read as a
    // fixed zero offset instead, the row would ignore the tap and price a different network.
    val limited = mutate("phase-shift-optimised", "transformers.csv", setColumn(_, "v_ang_max", "0.25"))
    assertEqualsDouble(solved(limited).objective, 37719.0815, 1e-3)
  }
