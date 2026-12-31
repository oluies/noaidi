package org.noaidi.lopf

import java.nio.file.Files
import org.noaidi.network.{CsvReader, Network}
import io.github.oluies.prima.{BnbParams, MilpStatus, PdhgParams}

/** Unit commitment against PyPSA's own mixed-integer solve.
  *
  * The fixture is purpose-built and its constraints were checked to bind before
  * anything was written against it: `mid` is off at snapshots 3-5 so the status
  * frame is not all-ones, and its `min_down_time` changes the optimum by 300
  * (16700 to 17000). Both matter — an all-ones schedule would be reproduced by
  * an implementation that never switches anything off, and a non-binding
  * constraint is one this suite could not tell apart from its absence.
  */
class UnitCommitmentSuite extends munit.FunSuite, CsvFixtures:

  override protected def tempPrefix: String = "noaidi-uc-"

  private def results(name: String): ujson.Value =
    ujson.read(Files.readString(goldens.resolve("results").resolve(s"$name.json")))("optimize")

  // The averaged method for the node LPs, which is `BnbParams`' own default too: under Halpern
  // (Prima 0.6.1) the two-event maintenance case closes its gap at 18,700 but leaves six nodes
  // unproven, so the search ends `Feasible` rather than `Optimal`.
  private val params = BnbParams(
    lp = PdhgParams(epsAbs = 1e-9, epsRel = 1e-9, maxIterations = 200_000),
    maxNodes = 20_000,
  )

  private def frameValue(frame: ujson.Value, row: Int, column: String): Double =
    val index = frame("columns").arr.indexWhere(_.str == column)
    assert(index >= 0, s"golden frame has no column '$column'")
    frame("values")(row)(index) match
      case ujson.Num(v)                             => v
      case o: ujson.Obj if o.value.contains("$nan") => Double.NaN
      case other                                    => fail(s"unexpected golden value $other")

  test("the objective matches PyPSA's") {
    assume(available, "goldens missing — run reference/generate_goldens.py")
    val expected = results("unit-commitment")
    assert(!expected.obj.contains("error"), s"golden solve failed: ${expected.obj.get("error")}")

    val result = UnitCommitment.solve(network("unit-commitment"), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, expected("objective").num, 1e-6 * 17000.0, s"${result.solution}")
  }

  test("the commitment schedule matches PyPSA's") {
    assume(available, "goldens missing")
    // The schedule, not just its cost. Several schedules can cost nearly the
    // same, so agreeing on the objective alone would not establish that the
    // binaries landed where PyPSA put them.
    val n        = network("unit-commitment")
    val expected = results("unit-commitment")("generator_status")
    val result   = UnitCommitment.solve(n, params)

    // Restricted to the committable units. PyPSA's status frame covers every
    // generator and reports 0 for a non-committable one -- `peak` here -- which
    // is a placeholder rather than a decision, since such a unit has no status.
    // Comparing it would assert agreement about something neither model decides.
    val gens = n.require("Generator")
    val committable = gens.ids.filter(g => gens.bool("committable", g))
    assert(committable.nonEmpty, "the fixture has no committable generator")

    var offCells = 0
    n.snapshots.indices.foreach { t =>
      committable.foreach { g =>
        val theirs = frameValue(expected, t, g) > 0.5
        if !theirs then offCells += 1
        assertEquals(result.committed(g, t), theirs, s"snapshot $t, generator $g")
      }
    }
    // Otherwise an implementation that commits everything always would pass.
    assert(offCells >= 3, s"only $offCells off-cells in the golden; the schedule is trivial")
  }

  test("generator dispatch matches PyPSA's") {
    assume(available, "goldens missing")
    val n        = network("unit-commitment")
    val expected = results("unit-commitment")("generator_p")
    val result   = UnitCommitment.solve(n, params)

    n.snapshots.indices.foreach { t =>
      n.require("Generator").ids.foreach { g =>
        assertEqualsDouble(result.output(g, t), frameValue(expected, t, g), 1e-4, s"snapshot $t, $g")
      }
    }
  }

  test("a committed unit respects its minimum output, and an idle one produces nothing") {
    assume(available, "goldens missing")
    // The disjunction that makes this a MILP rather than an LP: off, or on and
    // at least p_min_pu * p_nom. A solver that treated p_min_pu as an ordinary
    // lower bound could not produce the zeros, and one that ignored it entirely
    // would put output below the minimum.
    val n      = network("unit-commitment")
    val gens   = n.require("Generator")
    val result = UnitCommitment.solve(n, params)
    var onCells = 0

    n.snapshots.indices.foreach { t =>
      gens.ids.foreach { g =>
        val p = result.output(g, t)
        if result.committed(g, t) then
          val floor = gens.float("p_nom", g) * gens.valueAt("p_min_pu", g, t)
          assert(p >= floor - 1e-4, s"snapshot $t, $g: $p below its minimum $floor")
          onCells += 1
        else assertEqualsDouble(p, 0.0, 1e-4, s"snapshot $t, $g is off but producing $p")
      }
    }
    assert(onCells > 0)
  }

  test("supply meets demand at every snapshot") {
    assume(available, "goldens missing")
    val n      = network("unit-commitment")
    val loads  = n.require("Load")
    val result = UnitCommitment.solve(n, params)

    n.snapshots.indices.foreach { t =>
      val supplied = n.require("Generator").ids.map(result.output(_, t)).sum
      val demanded = loads.ids.map(loads.valueAt("p_set", _, t)).sum
      assertEqualsDouble(supplied, demanded, 1e-4, s"snapshot $t")
    }
  }

  test("minimum down time is enforced, and it is what makes this fixture cost 17000") {
    assume(available, "goldens missing")
    // The constraint binds: PyPSA gives 16700 without it and 17000 with it. So
    // an implementation that dropped it would come out 300 cheap -- cheaper than
    // the network permits, which is the direction that cannot be caught
    // downstream. Checked structurally as well as by cost: every off-run of a
    // unit with min_down_time > 1 must be at least that long.
    val n      = network("unit-commitment")
    val gens   = n.require("Generator")
    val result = UnitCommitment.solve(n, params)

    gens.ids.foreach { g =>
      val minDown = if gens.static.contains("min_down_time") then gens.int("min_down_time", g) else 0
      if minDown > 1 then
        val schedule = n.snapshots.indices.map(result.committed(g, _))
        // Run-lengths of consecutive off snapshots, ignoring one that runs to the
        // end of the horizon since it is not required to complete.
        var runStart = -1
        schedule.zipWithIndex.foreach { (on, t) =>
          if !on && runStart < 0 then runStart = t
          if on && runStart >= 0 then
            assert(t - runStart >= minDown, s"$g was off for ${t - runStart} < $minDown from $runStart")
            runStart = -1
        }
    }
  }

  test("a network with ramp limits is rejected rather than under-constrained") {
    assume(available, "goldens missing")
    // Ramp limits are ordinary in a commitment study and are not modelled.
    // Ignoring one gives a schedule the network cannot follow, and it comes out
    // cheaper, so it has to be refused.
    val dir = copyOf("unit-commitment")
    val target = dir.resolve("generators.csv")
    val lines  = Files.readString(target).linesIterator.toIndexedSeq
    val edited = (lines.head + ",ramp_limit_up") +: lines.tail.map(_ + ",0.5")
    Files.writeString(target, edited.mkString("\n") + "\n")

    val broken  = CsvReader.read(dir, schema, "unit-commitment")
    val failure = intercept[UnitCommitment.UnsupportedNetwork](UnitCommitment.solve(broken, params))
    assert(failure.getMessage.contains("ramp"), failure.getMessage)
  }

  test("a ramp limit arriving only as a series is rejected too") {
    assume(available, "goldens missing")
    // The regression, at the site where it happened. The test above appends a
    // *static* `ramp_limit_up`, which the old `static.contains` sweep already
    // caught; this one writes the series file with no static counterpart, which
    // it did not. `ramp_limit_up` is `static or series` in PyPSA -- the guard
    // one block above it in the source says so about `stand_by_cost` and the
    // ramp check asserted the opposite -- so without this, reverting
    // `UnitCommitment.reject` to the old sweep leaves every test green.
    val dir = copyOf("unit-commitment")

    // Deliberately not touching generators.csv: the static column stays absent,
    // so a reader that only consults it sees no limit anywhere.
    val original   = CsvReader.read(dir, schema, "unit-commitment")
    val generators = original.require("Generator").ids
    val header     = ("" +: generators).mkString(",")
    val rows =
      original.snapshots.indices.map(t => (t.toString +: generators.map(_ => "0.4")).mkString(","))
    Files.writeString(dir.resolve("generators-ramp_limit_up.csv"), (header +: rows).mkString("\n") + "\n")

    val broken = CsvReader.read(dir, schema, "unit-commitment")
    assert(!broken.require("Generator").static.contains("ramp_limit_up"),
      "the fixture gained a static column, so this no longer tests the series path")
    assert(broken.require("Generator").series.contains("ramp_limit_up"),
      "the series file was not read, so this asserts nothing")

    val failure = intercept[UnitCommitment.UnsupportedNetwork](UnitCommitment.solve(broken, params))
    assert(failure.getMessage.contains("ramp"), failure.getMessage)
  }

  test("a network with transmission is refused rather than solved bus-by-bus") {
    assume(available, "goldens missing")
    // The balance rows carry no flow variables, so a multi-bus network would be
    // solved with every bus forced to balance locally: import and export are
    // deleted, and the answer comes back either spuriously infeasible or far
    // more expensive than the real network's. Nothing caught this because the
    // only fixture is a single bus with no branches.
    val dir = copyOf("unit-commitment")
    Files.writeString(
      dir.resolve("buses.csv"),
      Files.readString(dir.resolve("buses.csv")).stripTrailing + "\nfar,110.0\n",
    )
    Files.writeString(dir.resolve("lines.csv"), "name,bus0,bus1,x,r,s_nom\nl,bus,far,1.0,0.0,500.0\n")

    val broken  = CsvReader.read(dir, schema, "unit-commitment")
    val failure = intercept[UnitCommitment.UnsupportedNetwork](UnitCommitment.solve(broken, params))
    assert(failure.getMessage.contains("Line"), failure.getMessage)
  }

  test("a load attached to a nonexistent bus is refused") {
    assume(available, "goldens missing")
    // It would match no balance row and simply vanish, and the schedule would
    // come out cheaper with no diagnostic. Lopf already guarded this; leaving
    // one entry point loud and the other silently wrong is the thing to avoid.
    val dir = copyOf("unit-commitment")
    // Only the data rows: a blanket replace would rename the `bus` *column* too,
    // which is a different (also rejected) error and not the one under test.
    val loads = dir.resolve("loads.csv")
    val rows  = Files.readString(loads).linesIterator.toIndexedSeq
    Files.writeString(
      loads,
      (rows.head +: rows.tail.map(_.replace(",bus", ",buss"))).mkString("\n") + "\n",
    )

    val broken  = CsvReader.read(dir, schema, "unit-commitment")
    val failure = intercept[UnitCommitment.UnsupportedNetwork](UnitCommitment.solve(broken, params))
    assert(failure.getMessage.contains("buss"), failure.getMessage)
  }

  test("a unit part-way through its minimum up time is held on at the horizon head") {
    assume(available, "goldens missing")
    // Two earlier versions of this test were vacuous, and the second taught me
    // why the obvious construction does not work. Solving the stock fixture
    // asserts nothing, because `base` runs throughout regardless. Making `base`
    // expensive does not help either: a `min_up_time` of 3 means starting it
    // later locks it on for three snapshots, so keeping it on from the start is
    // genuinely cheaper and it stays committed with or without the residual rows
    // -- PyPSA agrees, at the same 91500.
    //
    // So the case is built rather than mutated: one expensive committable unit
    // that is never needed, beside ample cheap capacity. Nothing but the residual
    // condition can justify running it. PyPSA holds it on at t = 0 and 1 at its
    // 50 MW minimum and releases it after, for 57000 against the 8000 an
    // unconstrained schedule costs. Disabling the residual rows makes this fail,
    // which is what the previous versions could not do.
    val dir = tempDir("noaidi-uc-residual-")
    Files.writeString(dir.resolve("buses.csv"), "name,v_nom,carrier\nbus,110.0,AC\n")
    Files.writeString(
      dir.resolve("generators.csv"),
      "name,bus,p_nom,p_min_pu,marginal_cost,committable,min_up_time,min_down_time\n" +
        "unit,bus,100.0,0.5,500.0,True,3,1\n" +
        "cheap,bus,500.0,0.0,10.0,False,0,0\n",
    )
    Files.writeString(dir.resolve("loads.csv"), "name,bus,p_set\nd,bus,200.0\n")
    Files.writeString(dir.resolve("snapshots.csv"), ",snapshot\n0,0\n1,1\n2,2\n3,3\n")

    val n      = CsvReader.read(dir, schema, "uc-residual")
    val gens   = n.require("Generator")
    val result = UnitCommitment.solve(n, params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")

    val forced = math.max(gens.int("min_up_time", "unit") - gens.int("up_time_before", "unit"), 0)
    assertEquals(forced, 2, "the fixture should force exactly two snapshots")

    (0 until forced).foreach { t =>
      assert(result.committed("unit", t), s"unit must be held on at snapshot $t")
      // Held on means held at its minimum, not merely flagged.
      assertEqualsDouble(result.output("unit", t), 50.0, 1e-4, s"snapshot $t")
    }
    // And released once the residual expires -- otherwise this would pass for an
    // implementation that commits everything always.
    (forced until n.snapshots.length).foreach { t =>
      assert(!result.committed("unit", t), s"unit should be free to shut down at snapshot $t")
    }
    // PyPSA's objective for this network. An unconstrained schedule costs 8000.
    assertEqualsDouble(result.objective, 57000.0, 1e-3, s"${result.solution}")
  }

  /** A copy of the commitment golden with extra or rewritten files. */
  private def fixtureWith(files: (String, String)*): Network =
    val dir = copyOf("unit-commitment")
    files.foreach((name, content) => Files.writeString(dir.resolve(name), content))
    CsvReader.read(dir, schema, "unit-commitment")

  test("a global constraint is refused, naming its own reason") {
    assume(available, "goldens missing")
    // Lopf models primary-energy caps and this does not, so a commitment network
    // carrying one would be solved with the cap deleted -- cheaper than the truth.
    // The message has to name that: routing it into the branch-flow diagnostic
    // reported "this network carries GlobalConstraint (1)" under a heading about
    // transmission, which states the wrong cause.
    val broken = fixtureWith(
      "global_constraints.csv" ->
        "name,type,carrier_attribute,sense,constant\nco2_limit,primary_energy,co2_emissions,<=,1000.0\n"
    )
    val failure = intercept[UnitCommitment.UnsupportedNetwork](UnitCommitment.solve(broken, params))
    assert(failure.getMessage.contains("global constraint"), failure.getMessage)
    assert(!failure.getMessage.contains("branch flows"), failure.getMessage)
  }

  test("a series-only stand-by cost is refused") {
    assume(available, "goldens missing")
    // The shape that slipped past a `static.contains` check: the attribute is
    // `static or series`, and PyPSA writes it as its own file when only the time
    // series is non-default. There is no static column here at all, so a guard
    // reading only the static value finds nothing and the cost is dropped --
    // over-committing becomes free and the schedule prices below the truth.
    val broken = fixtureWith(
      "generators-stand_by_cost.csv" ->
        ",base\n0,0.0\n1,0.0\n2,25.0\n3,0.0\n4,0.0\n5,0.0\n6,0.0\n7,0.0\n"
    )
    val failure = intercept[UnitCommitment.UnsupportedNetwork](UnitCommitment.solve(broken, params))
    assert(failure.getMessage.contains("stand_by_cost"), failure.getMessage)
  }

  test("a priced attribute is refused even with no snapshots to sweep") {
    assume(available, "goldens missing")
    // The per-snapshot sweep replaced a static read, which narrowed the guard: a
    // network with no snapshots evaluated nothing at all. Degenerate, but a guard
    // whose whole purpose is to let nothing priced through should not have a
    // hole. Built from scratch rather than by emptying the golden's snapshots,
    // because the reader rightly refuses a series file with more rows than the
    // network has snapshots.
    val dir = tempDir("noaidi-uc-empty-")
    Files.writeString(dir.resolve("buses.csv"), "name,v_nom,carrier\nbus,110.0,AC\n")
    Files.writeString(
      dir.resolve("generators.csv"),
      "name,bus,p_nom,p_min_pu,marginal_cost,committable,stand_by_cost\n" +
        "unit,bus,100.0,0.5,10.0,True,25.0\n",
    )
    Files.writeString(dir.resolve("loads.csv"), "name,bus,p_set\nd,bus,50.0\n")
    Files.writeString(dir.resolve("snapshots.csv"), ",snapshot\n")

    val broken  = CsvReader.read(dir, schema, "uc-empty")
    assertEquals(broken.snapshots.length, 0, "the fixture should have no snapshots")
    val failure = intercept[UnitCommitment.UnsupportedNetwork](UnitCommitment.solve(broken, params))
    assert(failure.getMessage.contains("stand_by_cost"), failure.getMessage)
  }

  test("a multi-period commitment network is refused, naming the periods") {
    assume(available, "goldens missing")
    // `Lopf` models multi-period dispatch and this does not, and the refusal
    // lives here rather than in a shared guard for that reason -- so it needs
    // its own test. Reaching it takes a network `Lopf` would accept: the
    // commitment fixture's own committable units, re-indexed across two
    // investment periods. Without this, the throw could be deleted or moved
    // behind a check that fires first and the suite would stay green.
    val broken = fixtureWith(
      "snapshots.csv" ->
        (",period,timestep,objective,stores,generators\n" +
          (0 until 8)
            .map(i => s"$i,${if i < 4 then 2030 else 2040},${i % 4},1.0,1.0,1.0")
            .mkString("\n") + "\n"),
      "investment_periods.csv" -> "period,objective,years\n2030,1.0,10\n2040,1.0,10\n",
    )
    assert(broken.isMultiPeriod, "the fixture is not multi-period, so this tests nothing")
    val failure = intercept[UnitCommitment.UnsupportedNetwork](UnitCommitment.solve(broken, params))
    assert(failure.getMessage.contains("2030"), failure.getMessage)
    assert(failure.getMessage.contains("2040"), failure.getMessage)
    assert(failure.getMessage.contains("commitment"), failure.getMessage)
  }

  // ---- The initial status, against PyPSA 1.4.0 (#180) ------------------------------------
  //
  // PyPSA rebuilds the history before the horizon from both counters: with
  // `down_time_before > 0` the unit was off for that many snapshots and on before them, and
  // otherwise on for `up_time_before` snapshots and off before them -- so with both at zero it
  // has been off indefinitely, and no residual binds. Each objective below is PyPSA's for the
  // same edit to `mid`, solved with HiGHS; `mid` has `min_down_time = 2`.

  /** The commitment golden with one attribute of `mid` set, the rest left at their values. */
  private def midWith(attribute: String, value: String, default: String): Network =
    mutate("unit-commitment", "generators.csv",
           setColumn(_, attribute, (id, current) =>
             if id == "mid" then value else if current.nonEmpty then current else default))

  test("a unit that was down before the horizon starts down, and serves out its residual") {
    assume(available, "goldens missing")
    val result = UnitCommitment.solve(midWith("down_time_before", "1", "0"), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    // Down for one snapshot of a two-snapshot minimum: held off at t = 0, and PyPSA keeps it
    // off at t = 1 too, since starting it there costs more than it saves.
    assert(!result.committed("mid", 0), "mid was down before the horizon and must stay down at t=0")
    assertEqualsDouble(result.objective, 19100.0, 1e-3, s"${result.solution}")
  }

  test("a unit with no recorded history is free from the first snapshot") {
    assume(available, "goldens missing")
    // `up_time_before = 0` and `down_time_before = 0`: off indefinitely, so its minimum down
    // time is long satisfied. PyPSA starts it at t = 0, paying the start-up, for 17,200.
    val result = UnitCommitment.solve(midWith("up_time_before", "0", "1"), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assert(result.committed("mid", 0), "nothing forces mid off at t=0")
    assertEqualsDouble(result.objective, 17200.0, 1e-3, s"${result.solution}")
  }

  // ---- What PyPSA's commitment solve reads and this one did not (#178, #179, #181, #184) ----

  private def refusesWith(word: String)(network: => Network): Unit =
    assume(available, "goldens missing")
    val failure = intercept[UnitCommitment.UnsupportedNetwork](UnitCommitment.solve(network, params))
    assert(failure.getMessage.contains(word), failure.getMessage)

  // Energy budgets were refused here and are built now, from `EnergySum` as in `Lopf` (#179).
  // Each objective is PyPSA 1.4.0's with HiGHS on the same edit of the commitment golden; the
  // unconstrained schedule costs 17,000. How a budget is spread over the snapshots is a face --
  // `base` and `mid` trade energy at one price wherever both run -- so what is asserted besides
  // the cost is the budget's total, which is the row itself.
  private def budgeted(budgets: (String, String, Double)*): Network =
    mutate("unit-commitment", "generators.csv", text =>
      Seq("e_sum_max" -> "inf", "e_sum_min" -> "-inf").foldLeft(text) { case (t, (attribute, default)) =>
        setColumn(t, attribute, (id, current) =>
          budgets.collectFirst { case (`id`, `attribute`, v) => v.toString }
            .getOrElse(if current.nonEmpty then current else default))
      })

  private def energy(result: UcResult, id: String): Double =
    (0 until 8).map(result.output(id, _)).sum

  test("an energy cap on a committable unit binds where PyPSA's does") {
    assume(available, "goldens missing")
    val result = UnitCommitment.solve(budgeted(("base", "e_sum_max", 800.0)), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    // `base` made 980 MWh unconstrained, and the 180 it may not make goes to `mid`.
    assertEqualsDouble(result.objective, 20300.0, 1e-3, s"${result.solution}")
    assertEqualsDouble(energy(result, "base"), 800.0, 1e-4, "e_sum_max is not tight")
  }

  test("an energy floor on a fixed unit binds where PyPSA's does") {
    assume(available, "goldens missing")
    val result = UnitCommitment.solve(budgeted(("peak", "e_sum_min", 100.0)), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    // `peak`, at 80, ran not at all unconstrained.
    assertEqualsDouble(result.objective, 21400.0, 1e-3, s"${result.solution}")
    assertEqualsDouble(energy(result, "peak"), 100.0, 1e-4, "e_sum_min is not tight")
  }

  test("a cap and a floor together match PyPSA's") {
    assume(available, "goldens missing")
    val result = UnitCommitment.solve(
      budgeted(("base", "e_sum_max", 800.0), ("peak", "e_sum_min", 100.0)), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 25300.0, 1e-3, s"${result.solution}")
  }

  test("the energy-budget golden solves to PyPSA's answer here as in Lopf") {
    assume(available, "goldens missing")
    // Nothing on it is committable, so the commitment model is its LP, and agrees with the
    // golden. It passed `reject` before #179 and came back Optimal at 7,320.
    val expected = results("energy-budget")("objective").num
    assertEqualsDouble(expected, 30600.0, 1e-3, "the golden is not the fixture this test was written for")
    val result = UnitCommitment.solve(network("energy-budget"), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, expected, 1e-6 * expected, s"${result.solution}")
  }

  // Set points were refused here and are built now, from `FixedDispatch` as in `Lopf` (#179).
  // Each objective is PyPSA 1.4.0's with HiGHS on the same edit of the commitment golden, which
  // costs 17,000 without one.
  test("a static set point on a committable unit pins it, and holds it on") {
    assume(available, "goldens missing")
    val result = UnitCommitment.solve(midWith("p_set", "40.0", ""), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 29700.0, 1e-3, s"${result.solution}")
    (0 until 8).foreach { t =>
      assertEqualsDouble(result.output("mid", t), 40.0, 1e-4, s"mid at snapshot $t")
      // Unconstrained, `mid` is off at 3-5; a positive set point needs its status at 1.
      assert(result.committed("mid", t), s"mid must be committed at snapshot $t")
    }
  }

  test("a set point given as a series pins only the snapshots it covers") {
    assume(available, "goldens missing")
    // `peak`, which is not committable and ran not at all, at 20 for snapshots 3 and 4. The
    // blank cells are NaN, no set point, and leave `peak` free elsewhere.
    val result = UnitCommitment.solve(fixtureWith(
      "generators-p_set.csv" -> ",peak\n0,\n1,\n2,\n3,20.0\n4,20.0\n5,\n6,\n7,\n"
    ), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 19800.0, 1e-3, s"${result.solution}")
    Seq(3, 4).foreach(t => assertEqualsDouble(result.output("peak", t), 20.0, 1e-4, s"peak at $t"))
  }

  test("a zero set point on a committable unit holds it off, through its minimum down time") {
    assume(available, "goldens missing")
    // `base` at 0 at snapshot 3. Its `p_min_pu` is 0.4, so the status has to go to 0 there, and
    // `min_down_time` 2 keeps it off at 4 as well.
    val result = UnitCommitment.solve(fixtureWith(
      "generators-p_set.csv" -> ",base\n0,\n1,\n2,\n3,0.0\n4,\n5,\n6,\n7,\n"
    ), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 23200.0, 1e-3, s"${result.solution}")
    Seq(3, 4).foreach(t => assert(!result.committed("base", t), s"base must be off at $t"))
  }

  test("a set point above the unit's rating is infeasible, as PyPSA reports it") {
    assume(available, "goldens missing")
    // `mid` is rated 100. PyPSA returns `warning`/`infeasible`; this is not a refusal.
    val result = UnitCommitment.solve(midWith("p_set", "120.0", ""), params)
    assertEquals(result.status, MilpStatus.Infeasible, s"${result.solution}")
  }

  test("an infinite set point is refused by name") {
    refusesWith("p_set")(midWith("p_set", "inf", ""))
  }

  // Maintenance was refused here and is scheduled now (#179, `Maintenance`). Each objective is
  // PyPSA 1.4.0's with HiGHS on the same edit of the commitment golden, which costs 17,000
  // unmaintained.
  private val maintenanceDefaults = Seq(
    "maintainable" -> "False", "maintenance_duration" -> "0.0",
    "maintenance_events" -> "1", "maintenance_pu" -> "1.0")

  /** The commitment golden with `values` set on `unit`, every other cell at its default. */
  private def maintained(unit: String, values: (String, String)*)(text: String): String =
    (maintenanceDefaults.map(_._1) ++ values.map(_._1)).distinct.foldLeft(text) { (t, column) =>
      val default = maintenanceDefaults.toMap.get(column)
      setColumn(t, column, (id, current) =>
        if id == unit then values.toMap.getOrElse(column, default.getOrElse(current))
        else default.getOrElse(current))
    }

  private def maintenance(result: UcResult, id: String): Seq[Double] =
    (0 until 8).map(result.inMaintenance(id, _))

  test("a committable unit goes out where it costs least, and stays committed through it") {
    assume(available, "goldens missing")
    val result = UnitCommitment.solve(mutate("unit-commitment", "generators.csv",
      maintained("base", "maintainable" -> "True", "maintenance_duration" -> "2.0")), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 21100.0, 1e-3, s"${result.solution}")
    // Snapshots 4 and 5, the two lowest loads, where `mid` can carry them.
    assertEquals(maintenance(result, "base").map(math.round), Seq(0L, 0L, 0L, 0L, 1L, 1L, 0L, 0L))
    // Out but committed at zero output: decommitting would pay 200 to shut down and 500 to start.
    Seq(4, 5).foreach { t =>
      assert(result.committed("base", t), s"base should stay committed at $t")
      assertEqualsDouble(result.output("base", t), 0.0, 1e-4, s"base at $t")
    }
  }

  test("a partial outage shrinks the minimum as well as the maximum") {
    assume(available, "goldens missing")
    // `mid` loses half its capacity for 3 snapshots. Out at 0-2, its 30 MW minimum is 15, which
    // is cheaper than unmaintained: 16,700 against 17,000.
    val result = UnitCommitment.solve(mutate("unit-commitment", "generators.csv",
      maintained("mid", "maintainable" -> "True", "maintenance_duration" -> "3.0",
                 "maintenance_pu" -> "0.5")), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 16700.0, 1e-3, s"${result.solution}")
    assertEqualsDouble(result.output("mid", 1), 15.0, 1e-4, "mid at its halved minimum")
  }

  test("a fixed unit's outage bounds its dispatch through rows") {
    assume(available, "goldens missing")
    // `base` made non-committable, so its 60 MW minimum is a floor the outage has to lift.
    val result = UnitCommitment.solve(mutate("unit-commitment", "generators.csv", text =>
      maintained("base", "maintainable" -> "True", "maintenance_duration" -> "2.0")(
        setColumn(text, "committable", (id, c) => if id == "base" then "False" else c))), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 21100.0, 1e-3, s"${result.solution}")
    assertEquals(maintenance(result, "base").map(math.round), Seq(0L, 0L, 0L, 0L, 1L, 1L, 0L, 0L))
    Seq(4, 5).foreach(t => assertEqualsDouble(result.output("base", t), 0.0, 1e-4, s"base at $t"))
  }

  test("two events take two disjoint windows") {
    assume(available, "goldens missing")
    val result = UnitCommitment.solve(mutate("unit-commitment", "generators.csv",
      maintained("mid", "maintainable" -> "True", "maintenance_duration" -> "2.0",
                 "maintenance_events" -> "2")), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 18700.0, 1e-3, s"${result.solution}")
    // Where is a face (PyPSA took 3-4 and 5-6); that it is four snapshots out is not.
    assertEqualsDouble(maintenance(result, "mid").sum, 4.0, 1e-6)
  }

  test("a window is measured in weighted hours, not in snapshots") {
    assume(available, "goldens missing")
    // Every snapshot two hours long against the `generators` weighting, so 3 hours of
    // maintenance take two snapshots, not three: PyPSA's 21,100, the same as 2 hours at 1.0.
    val result = UnitCommitment.solve(mutateAll("unit-commitment",
      "generators.csv" -> maintained("base", "maintainable" -> "True", "maintenance_duration" -> "3.0"),
      "snapshots.csv"  -> (setColumn(_, "generators", "2.0"))), params)
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 21100.0, 1e-3, s"${result.solution}")
    assertEquals(maintenance(result, "base").map(math.round), Seq(0L, 0L, 0L, 0L, 1L, 1L, 0L, 0L))
  }

  test("what PyPSA's strict consistency check raises on is refused") {
    // A duration that is not positive, and events that need more than the 8-hour horizon.
    refusesWith("maintenance_duration")(mutate("unit-commitment", "generators.csv",
      maintained("base", "maintainable" -> "True")))
    refusesWith("horizon")(mutate("unit-commitment", "generators.csv",
      maintained("base", "maintainable" -> "True", "maintenance_duration" -> "9.0")))
    refusesWith("horizon")(mutate("unit-commitment", "generators.csv",
      maintained("base", "maintainable" -> "True", "maintenance_duration" -> "5.0",
                 "maintenance_events" -> "2")))
    refusesWith("maintenance_events")(mutate("unit-commitment", "generators.csv",
      maintained("base", "maintainable" -> "True", "maintenance_duration" -> "2.0",
                 "maintenance_events" -> "0")))
  }

  test("a start-up or shut-down cost that varies by snapshot is refused") {
    // PyPSA charges both per snapshot; this reads the static value once.
    refusesWith("start_up_cost")(fixtureWith(
      "generators-start_up_cost.csv" -> ",mid\n0,200.0\n1,200.0\n2,200.0\n3,900.0\n4,200.0\n5,200.0\n6,200.0\n7,200.0\n"
    ))
    refusesWith("shut_down_cost")(fixtureWith(
      "generators-shut_down_cost.csv" -> ",mid\n0,100.0\n1,100.0\n2,100.0\n3,0.0\n4,100.0\n5,100.0\n6,100.0\n7,100.0\n"
    ))
  }

  test("the mixed-integer solve can be named, and sees the problem as built") {
    assume(available, "goldens missing")
    // How a case is exported as a reproducer (oluies/prima#104): the solver passed in receives
    // the problem and its integer columns, and the result is the default's when it delegates.
    var seen: Option[(Int, Int)] = None
    val result = UnitCommitment.solve(network("unit-commitment"), params, (problem, integers, bnb) =>
      seen = Some((problem.numVariables, integers.size))
      io.github.oluies.prima.BranchAndBound.solve(problem, integers, bnb))
    assertEquals(result.status, MilpStatus.Optimal, s"${result.solution}")
    assertEqualsDouble(result.objective, 17000.0, 1e-3)
    // Two committable units over eight snapshots: sixteen binary statuses.
    assertEquals(seen.map(_._2), Some(16))
  }

  test("a non-default sign on a generator and a load enters the balance as PyPSA's does") {
    assume(available, "goldens missing")
    // The commitment golden plus `flex`, a generator with sign -1 -- a consumer bidding 20 --
    // and `inj`, a load with sign +1, so an injection of 25 (#178). This used to be refused,
    // and before that solved with both signs at their defaults, for 11,400.
    val network = fixtureWith(
      "generators.csv" ->
        """name,bus,control,p_nom,p_min_pu,marginal_cost,committable,start_up_cost,shut_down_cost,min_up_time,min_down_time,sign
          |base,bus,Slack,150.0,0.4,10.0,True,500.0,200.0,3,2,1.0
          |mid,bus,PQ,100.0,0.3,30.0,True,200.0,100.0,1,2,1.0
          |peak,bus,PQ,80.0,0.0,80.0,False,0.0,0.0,0,0,1.0
          |flex,bus,PQ,30.0,0.0,-20.0,False,0.0,0.0,0,0,-1.0
          |""".stripMargin,
      "loads.csv" -> "name,bus,sign\nd,bus,-1.0\ninj,bus,1.0\n",
      "loads-p_set.csv" ->
        ",d,inj\n0,200.0,25.0\n1,100.0,25.0\n2,200.0,25.0\n3,120.0,25.0\n4,90.0,25.0\n5,100.0,25.0\n6,190.0,25.0\n7,210.0,25.0\n",
    )
    val result = UnitCommitment.solve(network, params)
    // PyPSA 1.4.0 with HiGHS on this network.
    assertEqualsDouble(result.objective, 12050.0, 1e-3, s"${result.solution}")
    // `flex` soaks up what `mid`'s minimum leaves over, and runs flat out while `mid` is off.
    Seq(5.0, 30.0, 5.0, 30.0, 30.0, 30.0, 15.0, 0.0).zipWithIndex.foreach { (expected, t) =>
      assertEqualsDouble(result.output("flex", t), expected, 1e-4, s"flex at snapshot $t")
    }
  }

  test("a fixed unit whose p_min_pu is above its p_max_pu is refused rather than swapped") {
    // `peak` is not committable, so its bounds are a box; PyPSA's is empty.
    refusesWith("lower bound")(mutate("unit-commitment", "generators.csv", text =>
      setColumn(setColumn(text, "p_min_pu", (id, c) => if id == "peak" then "0.6" else if c.nonEmpty then c else "0.0"),
                "p_max_pu", (id, c) => if id == "peak" then "0.4" else if c.nonEmpty then c else "1.0")))
  }
