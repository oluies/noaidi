package org.noaidi.lopf

import java.nio.file.Files
import io.github.oluies.prima.SolveStatus
import org.noaidi.network.{CsvReader, Network}

/** Unit commitment on a network: committable generators inside the LOPF, against PyPSA.
  *
  * The `network-commitment` golden has a three-bus triangle with line A-C rated 60 MW. `coalA`
  * shuts down for the two low-load snapshots its minimum down time allows and restarts,
  * paying its start-up twice; `gasC`, off before the horizon, starts at once. PyPSA pays
  * 40,685. Until [[Committables]] existed, the LOPF refused every committable unit and
  * [[UnitCommitment]] refused every network with a branch.
  */
class NetworkCommitmentSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-network-commitment-"

  private val params = Lopf.defaultParams.copy(epsAbs = 1e-9, epsRel = 1e-9, maxIterations = 200_000)

  private def results(name: String): ujson.Value =
    ujson.read(Files.readString(goldens.resolve("results").resolve(s"$name.json")))("optimize")

  private def frameValue(frame: ujson.Value, row: Int, column: String): Double =
    val index = frame("columns").arr.indexWhere(_.str == column)
    assert(index >= 0, s"golden frame has no column '$column'")
    frame("values")(row)(index).num

  private def solved(network: Network): LopfResult =
    val result = Lopf.solve(network, params)
    assertEquals(result.status, SolveStatus.Optimal, s"${result.solution}")
    result

  test("the objective, the schedule, the dispatch and the flows match PyPSA's") {
    assume(available, "goldens missing")
    val expected = results("network-commitment")
    assert(!expected.obj.contains("error"), s"golden solve failed: ${expected.obj.get("error")}")
    val target = expected("objective").num
    assertEqualsDouble(target, 40685.0, 1e-3, "the golden is not the fixture this test was written for")

    val n      = network("network-commitment")
    val result = solved(n)
    assertEqualsDouble(result.objective, target, 1e-6 * target, s"against PyPSA's $target")
    n.snapshots.indices.foreach { t =>
      Seq("coalA", "gasC").foreach { g =>
        assertEquals(result.committed(g, t), frameValue(expected("generator_status"), t, g) > 0.5,
          s"$g's status at snapshot $t")
      }
      Seq("coalA", "gasC", "peakB").foreach { g =>
        assertEqualsDouble(result.dispatch("Generator", g, t), frameValue(expected("generator_p"), t, g),
          1e-4, s"$g at snapshot $t")
      }
      Seq("AB", "BC", "AC").foreach { l =>
        assertEqualsDouble(result.dispatch("Line", l, t), frameValue(expected("line_p0"), t, l),
          1e-4, s"line $l at snapshot $t")
      }
    }
  }

  test("a unit off for its minimum down time restarts and pays its start-up again") {
    assume(available, "goldens missing")
    val result = solved(network("network-commitment"))
    assertEquals((0 until 8).map(result.committed("coalA", _)),
                 Seq(true, true, true, false, false, true, true, true))
    // Off means off: its 100 MW floor does not hold while the status is 0.
    Seq(3, 4).foreach(t => assertEqualsDouble(result.dispatch("Generator", "coalA", t), 0.0, 1e-5))
  }

  test("the single-bus commitment golden solves here as UnitCommitment solves it") {
    assume(available, "goldens missing")
    val result = solved(network("unit-commitment"))
    assertEqualsDouble(result.objective, 17000.0, 1e-3)
    assertEquals((0 until 8).map(result.committed("mid", _)),
                 Seq(true, true, true, false, false, false, true, true))
  }

  test("a start-up cost that varies by snapshot is charged where the start happens") {
    assume(available, "goldens missing")
    // `gasC` starts at snapshot 0 only; 500 there and 300 elsewhere gives PyPSA's 40,885, 200
    // above the golden. UnitCommitment refuses such a series; the LOPF builds it.
    val dir = copyOf("network-commitment")
    Files.writeString(dir.resolve("generators-start_up_cost.csv"),
      ",gasC\n0,500.0\n1,300.0\n2,300.0\n3,300.0\n4,300.0\n5,300.0\n6,300.0\n7,300.0\n")
    val result = solved(CsvReader.read(dir, schema, "network-commitment"))
    assertEqualsDouble(result.objective, 40885.0, 1e-3)
  }

  private def refusesWith(word: String)(network: => Network): Unit =
    val failure = intercept[Lopf.UnsupportedNetwork](Lopf.build(network))
    assert(failure.getMessage.contains(word), failure.getMessage)

  private def coalWith(column: String, value: String): Network =
    mutate("network-commitment", "generators.csv",
           setColumn(_, column, (id, c) => if id == "coalA" then value else c))

  test("what is still a different formulation is refused, each by name") {
    assume(available, "goldens missing")
    refusesWith("extendable")(coalWith("p_nom_extendable", "True"))
    refusesWith("ramp-limited")(coalWith("ramp_limit_up", "0.5"))
    refusesWith("stand_by_cost")(coalWith("stand_by_cost", "10.0"))
    refusesWith("maintainable")(mutate("network-commitment", "generators.csv", text =>
      setColumn(setColumn(text, "maintainable", (id, _) => if id == "coalA" then "True" else "False"),
                "maintenance_duration", (id, _) => if id == "coalA" then "1.0" else "0.0")))
  }
