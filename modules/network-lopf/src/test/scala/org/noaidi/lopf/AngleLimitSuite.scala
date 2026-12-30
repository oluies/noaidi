package org.noaidi.lopf

import java.nio.file.Files
import io.github.oluies.prima.{PdhgParams, RowExpansion, SolveStatus}

/** A voltage-angle limit, `v_ang_max`, on an AC line and a transformer, against PyPSA (#183).
  *
  * The `angle-limit` golden puts both below their thermal ratings. Line AB carries exactly
  * `deg2rad(2) / x_pu_eff` = 42.237 MW against an `s_nom` of 500. The transformer's 1 degree
  * phase shift moves its bounds by `deg2rad(1) / x_pu_eff`, so it carries 139.626 MW: `cap -
  * offset`, not the 209.44 of `cap` alone. PyPSA pays 62,535.45, against 24,400 without the
  * limits. Until #183 this port refused the attribute, and before that it ignored it.
  */
class AngleLimitSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-angle-limit-"

  private val params = Lopf.defaultParams.copy(epsAbs = 1e-9, epsRel = 1e-9, maxIterations = 500_000)

  private def results(name: String): ujson.Value =
    ujson.read(Files.readString(goldens.resolve("results").resolve(s"$name.json")))("optimize")

  private def frameValue(frame: ujson.Value, row: Int, column: String): Double =
    val index = frame("columns").arr.indexWhere(_.str == column)
    assert(index >= 0, s"golden frame has no column '$column'")
    frame("values")(row)(index).num

  test("the objective and both branch flows match PyPSA's") {
    assume(available, "goldens missing")
    val expected = results("angle-limit")
    assert(!expected.obj.contains("error"), s"golden solve failed: ${expected.obj.get("error")}")
    val target = expected("objective").num
    assertEqualsDouble(target, 62535.4502, 1e-3, "the golden is not the fixture this test was written for")

    val n      = network("angle-limit")
    val result = Lopf.solve(n, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, target, 1e-6 * target, s"against PyPSA's $target")
    n.snapshots.indices.foreach { t =>
      assertEqualsDouble(result.dispatch("Line", "AB", t), frameValue(expected("line_p0"), t, "AB"),
        1e-4, s"line AB at snapshot $t")
      assertEqualsDouble(result.dispatch("Transformer", "AC", t),
        frameValue(expected("transformer_p0"), t, "AC"), 1e-4, s"transformer at snapshot $t")
    }
  }

  test("each branch sits on its angle bound, the transformer's moved by its phase shift") {
    assume(available, "goldens missing")
    val result = Lopf.solve(network("angle-limit"), params)
    val xLine  = 10.0 / (110.0 * 110.0)
    val xTrafo = 0.1 * 1.0 / 400.0
    val line   = math.toRadians(2.0) / xLine
    val trafo  = math.toRadians(3.0) / xTrafo - math.toRadians(1.0) / xTrafo
    (0 until 3).foreach { t =>
      assertEqualsDouble(result.dispatch("Line", "AB", t), line, 1e-5, s"line at its cap, snapshot $t")
      // 139.626, not the 209.44 a bound without the shift would give.
      assertEqualsDouble(result.dispatch("Transformer", "AC", t), trafo, 1e-5,
        s"transformer at cap minus offset, snapshot $t")
    }
  }

  test("without the limits the network is PyPSA's unconstrained answer") {
    assume(available, "goldens missing")
    // Both blanked, which reads as the default, +inf. PyPSA serves both loads from the cheap
    // unit for 24,400, measured when the golden was made.
    val free = mutateAll("angle-limit",
                         "lines.csv"        -> (setColumn(_, "v_ang_max", "")),
                         "transformers.csv" -> (setColumn(_, "v_ang_max", "")))
    val result = Lopf.solve(free, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 24400.0, 1e-3, s"${result.solution}")
  }

  test("v_ang_min changes nothing, as upstream") {
    assume(available, "goldens missing")
    // Deprecated in PyPSA 1.4.0 and ignored there: `v_ang_max` applies symmetrically. A tight
    // `v_ang_min` on both branches must leave the answer where `v_ang_max` alone puts it.
    // (The other half of what PyPSA selects -- only lines whose carrier is AC -- has no golden
    // to test it on: none carries a DC line.)
    val reference = Lopf.solve(network("angle-limit"), params)
    val withMin = mutateAll("angle-limit",
                            "lines.csv"        -> (setColumn(_, "v_ang_min", "-0.001")),
                            "transformers.csv" -> (setColumn(_, "v_ang_min", "-0.001")))
    val result = Lopf.solve(withMin, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, reference.objective, 1e-6 * reference.objective,
      "v_ang_min moved the answer")
  }

  test("the angle rows keep the row identity Sclopf depends on, beside a later equality") {
    assume(available, "goldens missing")
    // The angle rows are inequalities. A store's energy balance is an equality, emitted later,
    // and an equality after an inequality takes a standard-form index that differs from its
    // original row, which `Sclopf.build` refuses as misindexed duals. Found by review (job 3431).
    val dir = copyOf("angle-limit")
    Files.writeString(dir.resolve("stores.csv"), "name,bus,e_nom,e_cyclic\nst,A,50.0,True\n")
    val withStore = org.noaidi.network.CsvReader.read(dir, schema, "angle-limit")
    assert(withStore.table("Store").exists(_.size == 1), "the store did not load")
    val translation = Lopf.build(withStore).translation
    val misindexed = (0 until translation.numOriginalRows).filterNot { r =>
      translation.expansionOf(r) match
        case RowExpansion.Direct(row)  => row == r
        case RowExpansion.Negated(row) => row == r
        case _                         => false
    }
    assertEquals(misindexed.toList, Nil,
      "a row does not map to the standard-form row of the same index, so Sclopf would refuse it")
  }
