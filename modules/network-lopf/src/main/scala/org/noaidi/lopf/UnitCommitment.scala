package org.noaidi.lopf

import io.github.oluies.prima.*
import org.noaidi.network.*
import scala.collection.mutable

/** Result of a unit-commitment solve. */
final class UcResult private[lopf] (
    val status: MilpStatus,
    private val dispatch: Map[(String, Int), Double],
    private val commitment: Map[(String, Int), Boolean],
    private val maintenance: Map[(String, Int), Double],
    val objective: Double,
    val bestBound: Double,
    val nodesExplored: Int,
    val solution: MilpSolution,
):
  /** Output in MW. */
  def output(generator: String, snapshot: Int): Double =
    dispatch.getOrElse(
      (generator, snapshot),
      throw new NoSuchElementException(s"no dispatch for '$generator' at snapshot $snapshot"),
    )

  /** Whether the unit is committed.
    *
    * A non-committable generator has no commitment decision, and this reports
    * `true` for one: it is always available, which is what the model does with
    * it — its output is bounded directly rather than through a status variable.
    *
    * PyPSA's `generators_t.status` frame instead carries 0 for such a generator,
    * because the frame spans every generator and has to put something there.
    * Neither is a decision, so the two are not compared.
    */
  def committed(generator: String, snapshot: Int): Boolean =
    commitment.getOrElse(
      (generator, snapshot),
      throw new NoSuchElementException(s"no commitment for '$generator' at snapshot $snapshot"),
    )

  /** A maintainable unit's maintenance status, PyPSA's `generators_t.maintenance`: 1 while an
    * outage covers the snapshot, 0 otherwise. 0 for a unit that is not maintainable.
    */
  def inMaintenance(generator: String, snapshot: Int): Double =
    maintenance.getOrElse((generator, snapshot), 0.0)

/** Unit commitment: which thermal units run, as well as how much they produce.
  *
  * Dispatch alone cannot express a unit that is either off or producing at least
  * some minimum — that is a disjunction, not an interval, and it is what makes
  * this a mixed-integer problem rather than a linear one. It is solved by
  * [[BranchAndBound]] over Prima, so the whole model stays inside this project's
  * own solver.
  *
  * ==The formulation==
  *
  * Per committable generator `g` and snapshot `t`, a binary `u[g,t]` and two
  * continuous switch variables:
  *
  * {{{
  * p_min_pu · p_nom · u  <=  p  <=  p_max_pu · p_nom · u     (on, or off and at zero)
  * su >= u[t] - u[t-1]                                        (a start-up happened)
  * sd >= u[t-1] - u[t]                                        (a shut-down happened)
  * sum of su over the last min_up_time snapshots   <= u[t]     (stay up once started)
  * sum of sd over the last min_down_time snapshots <= 1 - u[t] (stay down once stopped)
  * }}}
  *
  * `su` and `sd` are continuous rather than binary on purpose. They are driven to
  * 0 or 1 by the constraints above whenever `u` is integral, and every objective
  * coefficient on them is a non-negative cost, so the optimum never inflates
  * them. Declaring them integer would triple the size of the search tree for a
  * decision that is already determined.
  *
  * ==What is not modelled==
  *
  * Ramp limits, and start-up profiles that depend on how long a unit has been
  * down. Both are rejected rather than ignored — see [[reject]].
  */
object UnitCommitment:

  final class UnsupportedNetwork(message: String) extends RuntimeException(message)

  /** A generator's commitment parameters, read once.
    *
    * Not named `Unit`, which is Scala's own type and shadows it here.
    */
  private final case class Committable(
      table: ComponentTable,
      id: String,
      pNom: Double,
      startUpCost: Double,
      shutDownCost: Double,
      minUp: Int,
      minDown: Int,
      upTimeBefore: Int,
      downTimeBefore: Int,
  ):
    /** Whether the unit was on in the snapshot before the horizon.
      *
      * PyPSA's `_status_history` rebuilds the history from both counters, and a positive
      * `down_time_before` wins: the unit was off for that many snapshots and on before them.
      * Otherwise it was on for `up_time_before` snapshots and off before them, so with both at
      * zero it has been off indefinitely. This read `up_time_before` alone, so a unit given
      * `down_time_before = 1` with the default `up_time_before = 1` started up, cheaper than
      * PyPSA's answer (#180).
      */
    def initiallyUp: Boolean = downTimeBefore == 0 && upTimeBefore > 0

    /** Snapshots at the head of the horizon whose status is already determined
      * by what the unit was doing before it.
      *
      * PyPSA enforces the '''residual''' condition, not merely a seed for the
      * linking equality: a unit that has already run `up_time_before` snapshots
      * must stay committed for a further `min_up_time − up_time_before`, and the
      * mirror holds for one that has been down. Seeding `u[-1]` alone leaves that
      * unconstrained, so this model would accept a schedule PyPSA rejects — and
      * accept it at a '''lower''' cost, the direction that cannot be caught
      * downstream.
      *
      * In the reference fixture `base` has `min_up_time = 3` against an
      * `up_time_before` of 1, so PyPSA holds it on at t = 0 and 1. That went
      * unnoticed because `base` runs throughout anyway.
      */
    def forcedPrefix: Int =
      if downTimeBefore > 0 then math.max(minDown - downTimeBefore, 0)
      else if upTimeBefore > 0 then math.max(minUp - upTimeBefore, 0)
      // Off indefinitely: any minimum down time is long served. This forced `min_down_time`
      // snapshots off, dearer than PyPSA's answer or infeasible (#180).
      else 0

    def forcedValue: Double = if initiallyUp then 1.0 else 0.0

  def solve(
      input: Network,
      params: BnbParams = BnbParams(),
      /** The mixed-integer solve itself: Prima's branch-and-bound unless the caller names
        * another. It sees the problem and its integer columns as built, which is also how one
        * is exported as a reproducer.
        */
      milpSolver: (LpProblem, Set[Int], BnbParams) => MilpSolution = BranchAndBound.solve,
  ): UcResult =
    val network = Active.only(StandardTypes.expand(input))
    reject(network)

    val snapshots = network.snapshots.indices
    if snapshots.isEmpty then throw new UnsupportedNetwork("network has no snapshots")

    val generators = network.require("Generator")
    val buses      = network.require("Bus").ids

    val committable = generators.ids.filter(isCommittable(generators, _))

    // Maintenance outages to place, and where each unit's may start (#179). See [[Maintenance]].
    val maintained = Maintenance.units(generators).map(u => u.id -> u).toMap
    val weights    = snapshots.map(network.weighting("generators", _))
    val windowEnds = maintained.view.mapValues(u => Maintenance.windowEnds(weights, u.duration)).toMap
    val units = committable.map { id =>
      Committable(
        table = generators,
        id = id,
        pNom = generators.float("p_nom", id),
        // `ComponentTable.float`/`int` already fall back to the schema default
        // when a column is absent, which is the normal case since PyPSA omits
        // columns left at their default. The local helpers that used to wrap
        // these re-implemented that fallback and hardcoded a default the schema
        // already carries -- two places to change, with the code silently
        // winning.
        startUpCost = generators.float("start_up_cost", id),
        shutDownCost = generators.float("shut_down_cost", id),
        minUp = generators.int("min_up_time", id),
        minDown = generators.int("min_down_time", id),
        // Read as counts rather than collapsed to a flag. PyPSA's
        // `up_time_before` defaults to 1, so a unit counts as having run before
        // the horizon -- not cosmetic, since the opposite convention charges a
        // start-up at t=0 to every unit that begins committed and the objective
        // comes out wrong by the sum of those while the schedule looks
        // identical. The magnitudes matter too, for `forcedPrefix`.
        upTimeBefore = generators.int("up_time_before", id),
        downTimeBefore = generators.int("down_time_before", id),
      )
    }

    // Derived once per (generator, snapshot) and read by all three loops. The
    // column bound and the `p - hi*u <= 0` row have to agree about `hi`, and
    // computing it twice from the same lookups left nothing enforcing that a
    // change to one site would reach the other.
    final case class Limits(lo: Double, hi: Double, committable: Boolean)
    val limits: Map[(String, Int), Limits] =
      (for
        t  <- snapshots
        id <- generators.ids
      yield
        val pNom = generators.float("p_nom", id)
        (id, t) -> Limits(
          lo = pNom * generators.valueAt("p_min_pu", id, t),
          hi = pNom * generators.valueAt("p_max_pu", id, t),
          committable = isCommittable(generators, id),
        )
      ).toMap

    val columns = mutable.LinkedHashMap.empty[(String, String, Int), Int]
    val bounds  = mutable.ArrayBuffer.empty[(Double, Double)]
    val costs   = mutable.ArrayBuffer.empty[Double]

    def declare(kind: String, id: String, t: Int, lo: Double, hi: Double, cost: Double): Int =
      val index = bounds.length
      columns((kind, id, t)) = index
      bounds += ((lo, hi))
      costs += cost
      index

    snapshots.foreach { t =>
      val weight = network.weighting("objective", t)
      generators.ids.foreach { id =>
        val limit = limits((id, t))
        val cost  = generators.valueAt("marginal_cost", id, t) * weight
        // A committable unit's lower bound is enforced by its status variable,
        // not by its box: the whole point is that zero is also allowed.
        // A committable unit's limits are coefficients on its status, so an infinite or NaN one
        // is not a limit at all. PyPSA does not solve it either: `p_nom = inf` there returns
        // `ok` with condition `unknown`, an objective of 0 and the load unmet (#186).
        if limit.committable && !(limit.lo.isFinite && limit.hi.isFinite) then
          throw new UnsupportedNetwork(
            s"committable generator '$id' has p_nom = ${generators.float("p_nom", id)}, so its " +
              s"limits at snapshot ${network.snapshots(t)} are ${limit.lo} and ${limit.hi}; a " +
              "commitment row multiplies them by the unit's status, and they have to be finite"
          )
        else if limit.committable then declare("p", id, t, 0.0, math.max(limit.hi, 0.0), cost): Unit
        // A committable unit with p_min_pu above p_max_pu is merely forced off, in both models.
        // A fixed one has an empty box, which PyPSA reports infeasible and this used to swap
        // into a range (#184).
        // A maintainable unit's limits are coefficients on its maintenance status, so they have
        // to be finite, as a committable unit's are.
        else if maintained.contains(id) && !(limit.lo.isFinite && limit.hi.isFinite) then
          throw new UnsupportedNetwork(
            s"maintainable generator '$id' has limits ${limit.lo} and ${limit.hi} at snapshot " +
              s"${network.snapshots(t)}; a maintenance row multiplies them by the unit's status, " +
              "and they have to be finite"
          )
        // A NaN limit is no limit on that side, as in `Lopf.activeBounds` and PyPSA (#186).
        else if limit.lo.isNaN || limit.hi.isNaN then
          declare("p", id, t,
                  if limit.lo.isNaN then Double.NegativeInfinity else limit.lo,
                  if limit.hi.isNaN then Double.PositiveInfinity else limit.hi, cost): Unit
        else if limit.lo > limit.hi then
          throw new UnsupportedNetwork(
            s"generator '$id' at snapshot ${network.snapshots(t)} has a lower bound of " +
              s"${limit.lo} above its upper bound of ${limit.hi} (p_min_pu above p_max_pu), " +
              "which makes PyPSA's problem infeasible there"
          )
        // Bounded by rows rather than by its box while it can be out: the rows move with `m`.
        else if maintained.contains(id) then
          declare("p", id, t, Double.NegativeInfinity, Double.PositiveInfinity, cost): Unit
        else declare("p", id, t, limit.lo, limit.hi, cost): Unit
      }
      maintained.foreach { (id, _) =>
        declare("m", id, t, 0.0, 1.0, 0.0): Unit
        // A start whose window does not fit is pinned off: `maint-start-horizon` upstream.
        declare("ms", id, t, 0.0, if windowEnds(id)(t) < snapshots.size then 1.0 else 0.0, 0.0): Unit
        if limits((id, t)).committable then
          declare("w", id, t, 0.0, Double.PositiveInfinity, 0.0): Unit
      }
      units.foreach { u =>
        declare("u", u.id, t, 0.0, 1.0, 0.0): Unit
        declare("su", u.id, t, 0.0, 1.0, u.startUpCost): Unit
        declare("sd", u.id, t, 0.0, 1.0, u.shutDownCost): Unit
      }
    }

    val builder = LpProblem.builder(bounds.length)
    bounds.zipWithIndex.foreach { case ((lo, hi), i) => builder.bounds(i, lo, hi) }
    costs.zipWithIndex.foreach { (c, i) => builder.objectiveCoefficient(i, c) }

    // Bus balance over generators and load only: there are no flow variables,
    // so this holds *locally* at each bus. That is why `reject` refuses a
    // network with any branch -- without flows, import and export are silently
    // deleted and a multi-bus network comes back either spuriously infeasible or
    // with a schedule far more expensive than the real one.
    //
    // Who sits on which bus is resolved once, before the loop, rather than by scanning every
    // generator and load at every (snapshot, bus): that scan is O(snapshots x buses x
    // entities). `groupBy` keeps table order within a bus, so each row's terms and each
    // demand's summands come out in the order the scan gave them.
    val generatorsOnBus = generators.ids.groupBy(id => generators.string("bus", id))
    val loads           = network.table("Load")
    val loadsOnBus      = loads.map(l => l.ids.groupBy(id => l.string("bus", id)))
    snapshots.foreach { t =>
      buses.foreach { bus =>
        // Signed as in `Lopf` and PyPSA's balance (#178).
        val terms = generatorsOnBus
          .getOrElse(bus, IndexedSeq.empty)
          .map(id => (columns(("p", id, t)), generators.float("sign", id)))
        val demand = loads
          .zip(loadsOnBus)
          // NaN skipped, as in `Lopf` and PyPSA: a blank load cell is no load there (#185).
          .map((l, byBus) =>
            byBus.getOrElse(bus, IndexedSeq.empty)
              .map(id => -l.float("sign", id) * l.valueAt("p_set", id, t)).filterNot(_.isNaN).sum)
          .getOrElse(0.0)
        if terms.nonEmpty || demand != 0.0 then builder.equalityConstraint(terms, demand)
      }
    }

    // A generator's set point pins its `p`, the rows `Lopf` builds from the same module, with
    // the same activity mask and the same refusal of an infinite one (#179). PyPSA applies it
    // to a committable unit too, in the loop that builds its commitment rows, so a set point
    // above zero holds the unit on and a zero one may hold it off. `FixedDispatch` keys a
    // column by component name and this model by `"p"`, hence the view.
    FixedDispatch.constrain(
      network,
      columns.collect { case (("p", id, t), index) => (generators.spec.name, id, t) -> index },
      builder,
      message => throw new UnsupportedNetwork(message),
    )

    snapshots.foreach { t =>
      units.foreach { u =>
        val p  = columns(("p", u.id, t))
        val on = columns(("u", u.id, t))
        val su = columns(("su", u.id, t))
        val sd = columns(("sd", u.id, t))

        val limit = limits((u.id, t))

        // p - p_max * u <= 0  and  p - p_min * u >= 0, with the same `hi` the
        // column bound was built from. A maintainable unit adds `α · w` on each side, `w` being
        // `u · m`, so its limits shrink by `maintenance_pu` while it is out and committed.
        val out = maintained.get(u.id).map(m => (columns(("w", u.id, t)), m.fraction))
        builder.lessThan(Seq((p, 1.0), (on, -limit.hi)) ++ out.map((w, a) => (w, a * limit.hi)), 0.0)
        builder.greaterThan(Seq((p, 1.0), (on, -limit.lo)) ++ out.map((w, a) => (w, a * limit.lo)), 0.0)

        // su - sd = u[t] - u[t-1], which pins both switch variables at once:
        // they cannot both be positive at an optimum because both carry a
        // non-negative cost, so the equality does the work of two inequalities.
        val previous = if t == 0 then None else Some(columns(("u", u.id, t - 1)))
        previous match
          case Some(before) =>
            builder.equalityConstraint(Seq((su, 1.0), (sd, -1.0), (on, -1.0), (before, 1.0)), 0.0)
          case None =>
            val initial = if u.initiallyUp then 1.0 else 0.0
            builder.equalityConstraint(Seq((su, 1.0), (sd, -1.0), (on, -1.0)), -initial)

        // The pre-horizon residual: what the unit was doing before t=0 can
        // still be binding at the head of the horizon.
        if t < u.forcedPrefix then builder.equalityConstraint(Seq((on, 1.0)), u.forcedValue)

        // Minimum up time: having started within the last `minUp` snapshots
        // forces the unit to still be on now.
        if u.minUp > 1 then
          val window = (math.max(0, t - u.minUp + 1) to t).map(i => (columns(("su", u.id, i)), 1.0))
          builder.lessThan(window :+ (on, -1.0), 0.0)

        // Minimum down time: mirror image against `1 - u`.
        if u.minDown > 1 then
          val window = (math.max(0, t - u.minDown + 1) to t).map(i => (columns(("sd", u.id, i)), 1.0))
          builder.lessThan(window :+ (on, 1.0), 1.0)
      }
    }

    // Maintenance scheduling (#179): the event count, each snapshot's coverage, and the status
    // reaching the dispatch. See [[Maintenance]] for the formulation and where it comes from.
    maintained.foreach { (id, unit) =>
      builder.equalityConstraint(snapshots.map(t => (columns(("ms", id, t)), 1.0)), unit.events.toDouble)
      snapshots.foreach { t =>
        val m = columns(("m", id, t))
        builder.equalityConstraint(
          (m, -1.0) +: Maintenance.covering(windowEnds(id), t).map(s => (columns(("ms", id, s)), 1.0)),
          0.0)
        val p     = columns(("p", id, t))
        val limit = limits((id, t))
        if limit.committable then
          val on = columns(("u", id, t))
          val w  = columns(("w", id, t))
          builder.lessThan(Seq((w, 1.0), (on, -1.0)), 0.0)
          builder.lessThan(Seq((w, 1.0), (m, -1.0)), 0.0)
          builder.greaterThan(Seq((w, 1.0), (on, -1.0), (m, -1.0)), -1.0)
        else
          // lo · (1 - α·m) <= p <= hi · (1 - α·m), written as PyPSA writes it.
          builder.lessThan(Seq((p, 1.0), (m, unit.fraction * limit.hi)), limit.hi)
          builder.greaterThan(Seq((p, 1.0), (m, unit.fraction * limit.lo)), limit.lo)
      }
    }

    // An energy budget over the horizon, the rows `Lopf` builds from the same module (#179).
    // Over `p` alone, as PyPSA's `define_total_supply_constraints`: a committed unit's status
    // does not enter it.
    EnergySum.constrain(generators, network, snapshots, (id, t) => columns(("p", id, t)), builder)

    val (problem, _) = builder.build()

    // Only the status variables are integer. `su` and `sd` follow from them.
    // And the maintenance starts, from which `m` and `w` follow.
    val integers = columns.collect { case ((("u" | "ms"), _, _), index) => index }.toSet

    val milp = milpSolver(problem, integers, params)

    val dispatch    = mutable.Map.empty[(String, Int), Double]
    val commitment  = mutable.Map.empty[(String, Int), Boolean]
    val maintenance = mutable.Map.empty[(String, Int), Double]
    if milp.primal.nonEmpty then
      snapshots.foreach { t =>
        maintained.keys.foreach(id => maintenance((id, t)) = milp.primal(columns(("m", id, t))))
        generators.ids.foreach { id =>
          dispatch((id, t)) = milp.primal(columns(("p", id, t)))
          commitment((id, t)) =
            if limits((id, t)).committable then milp.primal(columns(("u", id, t))) > 0.5
            else true
        }
      }

    UcResult(
      status = milp.status,
      dispatch = dispatch.toMap,
      commitment = commitment.toMap,
      maintenance = maintenance.toMap,
      objective = milp.objectiveValue,
      bestBound = milp.bestBound,
      nodesExplored = milp.nodesExplored,
      solution = milp,
    )

  private def isCommittable(table: ComponentTable, id: String): Boolean =
    table.spec.attribute("committable").isDefined &&
      table.static.contains("committable") &&
      table.bool("committable", id)

  /** Refuse what this formulation does not model.
    *
    * Everything here would otherwise be dropped silently and produce a schedule
    * cheaper than the network permits — the direction that cannot be caught
    * downstream, and the failure this port keeps designing against.
    */
  private def reject(network: Network): Unit =
    // Any transmission at all. The balance rows carry no flow variables, so a
    // network with branches is not being solved with its transmission ignored --
    // it is being solved with every bus forced to balance on its own. `Lopf`
    // models flows and refuses only what it cannot build; this refuses the whole
    // class, because a commitment model without flows is a single-bus model.
    // Global constraints get their own refusal, ahead of the branch check.
    // Merely dropping them from `handled` routed a CO2 cap into the
    // transmission diagnostic -- "this network carries GlobalConstraint (1)"
    // under a message about branch flows -- which states the wrong cause and
    // points the reader at the wrong fix. Lopf models primary-energy caps; this
    // does not, and solving with the cap deleted prices the schedule below the
    // truth.
    network.table("GlobalConstraint").foreach { table =>
      if table.size > 0 then
        throw new UnsupportedNetwork(
          s"network has ${table.size} global constraint(s); emissions and primary-energy caps " +
            "are not modelled here, and dropping one would price the schedule below the truth"
        )
    }

    val handled = Set("Generator", "Load", "Bus", "Carrier",
                      "SubNetwork", "LineType", "TransformerType", "Shape")
    val unhandled = network.tables.values.filter(t => t.size > 0 && !handled.contains(t.spec.name))
    if unhandled.nonEmpty then
      throw new UnsupportedNetwork(
        "unit commitment is formulated without branch flows, so it models a single bus; " +
          "this network carries " + unhandled.map(t => s"${t.spec.name} (${t.size})").mkString(", ")
      )

    // A one-port whose bus does not exist matches no balance row, so it simply
    // vanishes -- a load disappears and the schedule comes out cheaper, with no
    // diagnostic. `Lopf` guards this through the same helper; leaving one entry
    // point loud and the other silently wrong is the thing to avoid.
    // Multi-period networks. `Lopf` models them now; this does not, and the
    // difference is deliberate rather than pending. The commitment horizon here
    // is a flat run of snapshots -- minimum up and down times, start-up and
    // shut-down costs and the `up_time_before` seed all chain across it -- and a
    // unit that does not exist for part of that run has no defined status at
    // those snapshots. Pinning its dispatch to zero, which is what `Lopf` does,
    // leaves the *status* variable free to sit at 1 and collect a start-up cost
    // for a unit that was never built.
    //
    // So the shared refusal is gone and this is its own, which is the honest
    // shape: a network `Lopf` accepts and this one does not.
    //
    // `Periods.reject` is *not* also called here. It returns immediately unless
    // `isMultiPeriod`, which the throw below has already excluded, so the call
    // did nothing but read as a second layer of protection.
    if network.isMultiPeriod then
      throw new UnsupportedNetwork(
        s"network declares investment period(s) ${network.investmentPeriods.mkString(", ")} and " +
          "a committable unit; commitment chains minimum up and down times across a flat horizon, " +
          "and a unit outside its build year has no status there. Lopf models multi-period " +
          "dispatch, but not with commitment"
      )

    Topology.danglingBusReferences(network).headOption.foreach { (component, id, port, bus) =>
      throw new UnsupportedNetwork(s"$component '$id' references unknown bus '$bus' via $port")
    }

    // Costs PyPSA charges and this objective does not. `stand_by_cost` is levied
    // per committed unit per snapshot, so ignoring it makes over-committing free
    // and the schedule comes out below the true cost -- the same reason ramp
    // limits are refused rather than ignored, and they were treated
    // inconsistently until now.
    network.table("Generator").foreach { table =>
      Seq("stand_by_cost", "marginal_cost_quadratic").foreach { attribute =>
        // Evaluated per snapshot, not read from the static column. Both are
        // `static or series` with `varying: true`, and a value arriving as
        // `generators-stand_by_cost.csv` with no static counterpart would slip
        // past a `static.contains` check and be dropped -- the same
        // under-pricing this guard exists to prevent. The ramp-limit check below
        // reads per snapshot for the same reason -- it did not, on the strength
        // of a claim that those attributes are static, and two of the four are
        // not.
        // Gated on the *data*, not the spec. Both attributes are declared in the
        // schema, so `spec.attribute(...).isDefined` is unconditionally true and
        // the sweep ran for every solve even when neither appears in the file --
        // and each `valueAt` on an absent column re-parses the default string, so
        // a few thousand generators over a year is tens of millions of parses to
        // find nothing. Checking the columns that exist still catches the
        // series-only case, since `valueAt` resolves the override where there is
        // one and the static or default value elsewhere.
        val present = table.static.contains(attribute) || table.series.contains(attribute)
        if present then
          table.ids.foreach { id =>
            // The static value too, not only the per-snapshot sweep: a network
            // with no snapshots would otherwise slip through a guard whose whole
            // point is to let nothing priced past. Each carries where it came
            // from, so a value buried in a year-long series is reported with its
            // snapshot rather than leaving the reader to search the file.
            val everywhere =
              ("statically", table.float(attribute, id)) +:
                network.snapshots.indices.map(t => (s"at snapshot $t", table.valueAt(attribute, id, t)))
            everywhere.foreach { (where, value) =>
              if value.isFinite && value != 0.0 then
                throw new UnsupportedNetwork(
                  s"generator '$id' has $attribute = $value $where; it enters PyPSA's objective " +
                    "and not this one, so ignoring it would price the schedule below the truth"
                )
            }
          }
      }
    }

    // Ramp limits, through the same reader [[Lopf]] builds its rows from.
    //
    // This was a `static.contains` sweep over the four attributes, under a
    // comment asserting they are "genuinely `varying: false`". Two of them are
    // not: `ramp_limit_up` and `ramp_limit_down` are `static or series` in
    // PyPSA, so a `generators-ramp_limit_up.csv` with no static counterpart
    // passed the guard untouched and the schedule ignored it -- the exact hole
    // the neighbouring `stand_by_cost` check was written to close, reproduced
    // one block below it.
    //
    // `Ramps.limited` reads per snapshot and so sees the series. It also carries
    // PyPSA's rule that a lone `ramp_limit_start_up` implies a full-rating up
    // limit, which the old sweep treated as a fourth independent attribute.
    val generators = network.table("Generator")
    generators.foreach { table =>
      table.ids.foreach { id =>
        if Ramps.limited(table, id, network.snapshots.indices) then
          throw new UnsupportedNetwork(
            s"generator '$id' is ramp-limited; commitment here has no ramp rows, and ignoring one " +
              "yields a schedule the network cannot actually follow"
          )
      }
    }

    // Maintenance is scheduled (#179), against what PyPSA's strict consistency check refuses.
    generators.foreach(Maintenance.reject(network, _, m => throw new UnsupportedNetwork(m)))

    // What PyPSA 1.4.0's commitment solve reads and this one did not, so each was a different
    // answer reported as `Optimal` (#179, #181). `sign` was one (#178), and the balance carries
    // it now.
    generators.foreach { table =>
      table.ids.foreach { id =>
        // An energy budget, a set point and maintenance were refused here too, and are built
        // now (#179).
        // Both are `static or series`, and PyPSA charges them per snapshot. This charges the
        // static value at every snapshot, so a series that differs from it is refused.
        Seq("start_up_cost", "shut_down_cost").foreach { attribute =>
          if table.series.contains(attribute) then
            val static = table.float(attribute, id)
            network.snapshots.indices.find(t => table.valueAt(attribute, id, t) != static).foreach {
              t =>
                throw new UnsupportedNetwork(
                  s"generator '$id' has $attribute = ${table.valueAt(attribute, id, t)} at snapshot " +
                    s"$t against $static statically; PyPSA charges it per snapshot, and this " +
                    "model charges the static value throughout"
                )
            }
        }
      }
    }

    Seq("StorageUnit", "Store").foreach { component =>
      network.table(component).foreach { table =>
        if table.size > 0 then
          throw new UnsupportedNetwork(
            s"network has ${table.size} $component(s); their energy balance couples snapshots " +
              "and is not modelled here"
          )
      }
    }

    network.table("Generator").foreach { table =>
      table.ids.foreach { id =>
        if table.spec.attribute("p_nom_extendable").isDefined &&
          table.static.contains("p_nom_extendable") &&
          table.bool("p_nom_extendable", id)
        then
          throw new UnsupportedNetwork(
            s"generator '$id' is extendable; commitment takes capacity as given"
          )
      }
    }
