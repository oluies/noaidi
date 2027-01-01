package org.noaidi.lopf

import io.github.oluies.prima.{BnbParams, BranchAndBound, KktError, LpProblem, LpSolution, LpSolver, MilpSolution,
                               MilpStatus, Pdhg, PdhgMethod, PdhgParams, RowTranslation, SolveStatus}
import org.noaidi.network.*
import org.noaidi.pf.Branches
import scala.collection.mutable

/** Linear optimal power flow: economic dispatch over a network's snapshots.
  *
  * Builds the LP, hands it to Prima, and maps the solution back onto component
  * names. This is the first module that connects the network model to the
  * solver, so the conventions it commits to are the ones everything above will
  * inherit.
  *
  * ==Scope==
  *
  * '''Dispatch and capacity.''' `p_nom_extendable` makes capacity a decision
  * rather than a given — see [[Expansion]], which also documents why PyPSA's
  * reported objective is the cost of the *change* and reads negative on
  * `ac-dc-meshed`. An annuitised `overnight_cost` and multi-investment-period
  * build years are both built: see [[Expansion.periodizedCost]] and
  * [[Expansion.annuity]], with `annuitised-capital`, `tx-cost-annuitised`,
  * `investment-periods-expansion` and `investment-periods-discounted` as the
  * fixtures. Modular capacity — `p_nom_mod`, an integer number of blocks — is
  * built too, as a mixed-integer problem solved by branch-and-bound (see
  * [[solve]]). What remains refused is three values rather than features: a missing `discount_rate`, a
  * non-positive `lifetime`, and investment periods of unequal length, each of
  * which makes the coefficient not a number. [[Expansion]] is the list that
  * counts; this one said `overnight_cost` was refused for some time after it
  * was built, which is the failure mode a second copy of a scope list has.
  *
  * '''Storage and stores''' carry state across snapshots — see [[Storage]] and
  * [[Stores]]. A `Store` is not a storage unit renamed: one signed power
  * variable rather than four, no efficiencies, and no power rating at all. Each
  * refuses its own remaining gaps — set points, per-period cycling and
  * quadratic costs.
  *
  * '''A controllable branch may deliver late.''' `delay` shifts a link's output
  * into a later snapshot, measured in elapsed time rather than in snapshots —
  * see [[Delays]], which also covers the wrap `cyclic_delay` controls and why
  * the arrival mask is not the same as a zero. It is the only thing in this
  * model that puts the two ends of one component in two different bus balances.
  *
  * '''Kirchhoff voltage law is enforced''' over a cycle basis of the passive
  * branches, which is PyPSA's own formulation rather than a bus-angle DC-OPF —
  * the brief is specific about that, because equivalence is judged against
  * PyPSA's output and the two formulations differ in their duals. Without these
  * the model is a relaxation: bus balance alone admits flow patterns no set of
  * voltage angles could produce, and on a network whose line ratings bind it
  * finds a cheaper answer than exists.
  *
  * ==Sign conventions==
  *
  * Taken from PyPSA, since the goldens are PyPSA's:
  *
  *   - A branch's flow variable is `p0`, the power entering the branch at `bus0`.
  *     So `bus0` sees `-p0` in its balance and `bus1` sees `+p0` for a lossless
  *     line, or `+efficiency * p0` for a link.
  *   - A load's `p_set` is consumption, entering its bus's balance negatively.
  *   - Generator output is positive.
  */
object Lopf:

  /** Indices of the LP's variables, so a solution can be read back. */
  final case class VariableMap(
      /** `(component, entity, snapshot) -> column index`. */
      columns: Map[(String, String, Int), Int],
      /** `(bus, snapshot) -> row index of that bus's balance constraint`. */
      balanceRows: Map[(String, Int), Int],
      /** `(component, entity, snapshot, side) -> row index of that ramp constraint`.
        *
        * Empty on a network with no ramp limits, which is most of them. Recorded for the same
        * reason `balanceRows` is: a ramp multiplier is part of a generator's reduced cost, so
        * without it the KKT identity at a ramped bus cannot be checked and a price that looks
        * wrong cannot be told from a price that is merely one of several.
        */
      rampRows: Map[(String, String, Int, Ramps.Side), Int] = Map.empty,
  ):
    def column(component: String, entity: String, snapshot: Int): Int =
      columns.getOrElse(
        (component, entity, snapshot),
        throw new NoSuchElementException(s"no variable for $component '$entity' at snapshot $snapshot"),
      )

  /** The optional constraint families, all off by default.
    *
    * One record rather than one parameter each. With three families `build` and `solve`
    * had grown to four and five overloads, each delegating to the next with one more
    * `off`, and a fourth family would have made six -- so the shape a reviewer asked for
    * when the third landed is here before the fourth arrives.
    *
    * Every default is "off", and that default is what a plain PyPSA network '''means''': each
    * of these lives in an `extra_functionality` callback that an export never carried, so
    * a file read back has none of them. Passing a config is how a caller says it has that
    * callback's contents in hand.
    *
    * Named rather than positional, which is the safety the overloads got for free from
    * having distinct types: `Families(ladder = ...)` cannot be mistaken for
    * `Families(terminal = ...)`, and a reader of a call site can see which family is meant
    * without counting commas.
    */
  final case class Families(
      hydro: HydroOps.Config = HydroOps.off,
      terminal: TerminalValue.Config = TerminalValue.off,
      ladder: BidLadder.Config = BidLadder.off,
      stability: Stability.Config = Stability.off,
  )

  object Families:
    /** Every family off, which is a plain PyPSA network. */
    val none: Families = Families()

  final case class Model(
      problem: LpProblem,
      translation: RowTranslation,
      map: VariableMap,
      /** The integer columns: one module count per modular asset, empty on a linear model. */
      integers: Set[Int] = Set.empty,
  )

  final class UnsupportedNetwork(message: String) extends RuntimeException(message)

  /** Turn a network into a dispatch LP.
    *
    * The optional families are off by default; see [[Families]] for why that default is
    * what a plain PyPSA network means.
    */
  def build(input: Network, families: Families = Families.none): Model =
    val hydro    = families.hydro
    val terminal = families.terminal
    val ladder   = families.ladder
    val stability = families.stability
    // Idempotent, and called here as well as in `solve` so a caller that builds
    // a model directly -- `Sclopf` does -- cannot get a network whose typed
    // branches still have no impedance.
    val expanded = StandardTypes.expand(input)
    val network  = Active.only(expanded)
    rejectUnhandled(network)
    rejectDanglingBuses(network)
    // Before everything else that reads a snapshot. A multi-period network's
    // snapshots are `(period, timestep)` pairs, and the reader collapses them to
    // the period alone -- so every later diagnostic would be phrased in terms of
    // duplicated labels for a network whose real problem is that this model does
    // not have periods at all.
    Periods.reject(network, m => throw new UnsupportedNetwork(m))
    // Beside `Periods.reject` rather than inside it: a snapshot weighting is not a period's,
    // and `Periods.reject` returns early on a flat index while every network has these.
    rejectSnapshotWeightings(network)
    // Only the delays PyPSA's own consistency check refuses. The rest are
    // modelled -- see `Delays`, and the shift applied in the balance rows below.
    //
    // On `expanded`, before `Active.only`. `check_dispatch_delays` reads
    // `component.static` with no activity filter, so PyPSA raises on an inactive
    // link with a negative or over-long delay while this port, given the filtered
    // network, dropped the row and returned `Optimal`. The point of reproducing
    // the check is to agree about which networks *have* an answer, and that
    // agreement has to hold for the rows PyPSA actually looks at.
    Delays.reject(expanded, m => throw new UnsupportedNetwork(m))
    // Ahead of `Expansion.reject`, which used to carry the committable half of
    // this itself for the extendable case only. One refusal rather than three
    // partial ones: the narrower checks each described a different fragment of
    // the same gap, and the fragment nobody had written down -- a unit that is
    // merely committable -- was the one that returned a number.
    Commitment.reject(network, m => throw new UnsupportedNetwork(m))
    Expansion.reject(network)
    // New in PyPSA 1.3.0, and invisible to every check above because its default
    // is inert: a pair of columns left at 0.0 is not a range. The other 1.3.0
    // refusal, piecewise costs, is in `CsvReader` -- that one is a file rather
    // than a value, and the reader is what meets it.
    // A transformer whose tap angle is a decision: `phase_shift_min < phase_shift_max`. One
    // column per snapshot, declared below; see [[PhaseShift]].
    val optimisedShift = PhaseShift.optimised(network, m => throw new UnsupportedNetwork(m))

    val snapshots = network.snapshots.indices
    if snapshots.isEmpty then throw new UnsupportedNetwork("network has no snapshots")


    val buses = network.table("Bus").map(_.ids).getOrElse(IndexedSeq.empty)
    if buses.isEmpty then throw new UnsupportedNetwork("network has no buses")

    // One variable per dispatchable entity per snapshot. Generators produce;
    // branches carry flow. Loads are data, not variables.
    val columns  = mutable.LinkedHashMap.empty[(String, String, Int), Int]
    val bounds   = mutable.ArrayBuffer.empty[(Double, Double)]
    val costs    = mutable.ArrayBuffer.empty[Double]

    def declare(component: String, entity: String, t: Int, lo: Double, hi: Double, cost: Double): Int =
      val index = bounds.length
      columns((component, entity, t)) = index
      bounds += ((lo, hi))
      costs += cost
      index

    // Selected by role rather than by name, so nothing carrying a bus0/bus1 is
    // silently dropped. Transformer is a passive branch too, and is now modelled:
    // `Cycles.impedance` refers it to `s_nom` and `tap_ratio` rather than to
    // `v_nom`, which is what made reusing the line formula a plausible wrong
    // answer and kept it refused until there was a network with one to check.
    def tablesWith(role: Role): IndexedSeq[ComponentTable] =
      network.tables.values.toIndexedSeq.filter(t => Role.of(t.spec) == role && t.size > 0)

    val passive      = tablesWith(Role.PassiveBranch)
    val controllable = tablesWith(Role.ControllableBranch)
    val attached     = tablesWith(Role.Attached)

    val generators = attached.filter(_.spec.name == "Generator")
    val loadTables = attached.filter(_.spec.name == "Load")
    val storage    = attached.find(_.spec.name == "StorageUnit")
    val stores     = attached.find(_.spec.name == "Store")

    storage.foreach(Storage.reject)
    stores.foreach(Stores.reject)

    // Elapsed hours per snapshot, from the `stores` weighting rather than the
    // `objective` one. They are separate columns of snapshots.csv and PyPSA
    // reads them for different purposes -- one scales energy, the other cost.
    // Every fixture but `storage-cycle` holds both at 1.0, so the confusion is
    // invisible everywhere else.
    def elapsedHours(t: Int): Double = network.weighting("stores", t)

    // Capacity variables: one per extendable entity for the whole horizon, not
    // one per snapshot. They are declared before anything else so that a network
    // with none produces exactly the column layout it did before expansion
    // existed.
    val expandable = (passive ++ controllable ++ attached)
      .map(table => table -> Expansion.extendables(table))
      .filter((_, ids) => ids.nonEmpty)

    expandable.foreach { (table, ids) =>
      val attribute = Expansion.nominalAttribute(table.spec.name)
      ids.foreach { id =>
        // A finite `{p,s,e}_nom_set` fixes the capacity (#182). PyPSA writes that as an
        // equality row, `define_fixed_nominal_constraints`, beside the `_min`/`_max` bounds;
        // here it is the column's own bounds, which is the same feasible set -- a `_set` outside
        // `[_min, _max]` is refused in `Expansion.reject`, where PyPSA's is infeasible.
        val set     = table.float(s"${attribute}_set", id)
        val (lo, hi) =
          if set.isFinite then (set, set)
          else (table.float(s"${attribute}_min", id), table.float(s"${attribute}_max", id))
        declare(
          Expansion.capacityKey(table.spec.name),
          id,
          Expansion.NoSnapshot,
          lo,
          hi,
          // Weighted by the periods the asset is active in, which on a flat index
          // is 1.0 and changes nothing. One column per asset either way -- see
          // `Expansion.costWeight` for why a build year does not get its own.
          Expansion.periodizedCost(network, table, id) * Expansion.costWeight(network, table, id),
        ): Unit
        // A modular asset's count of modules, a non-negative integer at no cost of its own:
        // PyPSA's `define_modular_variables`. Its row is emitted with the equalities below.
        Expansion.moduleSize(table, id).foreach { _ =>
          declare(Expansion.modulesKey(table.spec.name), id, Expansion.NoSnapshot,
                  0.0, Double.PositiveInfinity, 0.0): Unit
        }
      }
    }

    /** Whether this entity's operational bounds come from a variable. */
    def extendable(table: ComponentTable, id: String): Boolean = Expansion.isExtendable(table, id)

    /** Zero bounds for an asset that does not exist at this snapshot.
      *
      * A multi-period asset is present only between its `build_year` and the
      * end of its `lifetime`. PyPSA masks its variables outside that window;
      * pinning the column to `[0, 0]` is the same restriction without a second
      * column layout, which matters because `Sclopf` copies this model's rows
      * one for one. The bound replaces `p_min_pu` as well as `p_max_pu` -- a
      * must-run unit that does not exist yet must be off, not at its floor.
      */
    // A lower bound above the upper one is refused rather than swapped (#184). The swap made
    // `p_min_pu` above `p_max_pu` -- an outage written as `p_max_pu = 0` under a must-run
    // floor, say -- into a unit that produces up to its floor during the outage, `Optimal`,
    // where PyPSA's LP is infeasible; and on a storage unit with a positive `p_min_pu` it made
    // the charging column negative, a second way to discharge. Only for an active asset: an
    // inactive one is pinned to zero, as PyPSA masks it.
    //
    // A NaN limit is no limit on that side, as in PyPSA (#186). It writes a fixed unit's
    // limits as rows, and linopy drops a row whose right-hand side is NaN -- which is what
    // `p_nom = inf` under the default `p_min_pu = 0` gives, `inf * 0`. So the lower side is
    // unbounded there, not zero: measured on PyPSA 1.4.0, an infinite backstop beside a
    // 50 MW unit meeting 80 MW costs 30,500, and this used to crash on "[NaN, NaN]".
    def activeBounds(table: ComponentTable, id: String, t: Int, rawLo: Double, rawHi: Double)
        : (Double, Double) =
      val lo = if rawLo.isNaN then Double.NegativeInfinity else rawLo
      val hi = if rawHi.isNaN then Double.PositiveInfinity else rawHi
      if !Periods.activeAt(network, table, id, t) then (0.0, 0.0)
      else if lo > hi then
        throw new UnsupportedNetwork(
          s"${table.spec.name} '$id' at snapshot ${network.snapshots(t)} has a lower bound of " +
            s"$lo above its upper bound of $hi (a per-unit minimum above the maximum), which " +
            "makes PyPSA's LP infeasible there"
        )
      else (lo, hi)

    // Maintenance outages to place on fixed-capacity generators and links (see [[Maintenance]]):
    // PyPSA's strict consistency check first, then each asset's windows. `Commitment.reject` has
    // already refused an extendable maintainable asset and a multi-period network.
    val maintainedTables = (generators ++ controllable).filter(t => Maintenance.units(t).nonEmpty)
    maintainedTables.foreach(Maintenance.reject(network, _, m => throw new UnsupportedNetwork(m)))
    val maintained: Map[(String, String), Maintenance.Outage] =
      maintainedTables.flatMap(t => Maintenance.units(t).map(u => (t.spec.name, u.id) -> u)).toMap
    val maintenanceWeights = snapshots.map(network.weighting("generators", _))
    val maintenanceEnds = maintained.view.mapValues(u => Maintenance.windowEnds(maintenanceWeights, u.duration)).toMap
    // A maintained asset's dispatch column is free, and its limits become rows that move with
    // the outage status -- recorded here, as PyPSA writes a fixed asset's limits as rows anyway.
    val maintainedLimits = mutable.Map.empty[(String, String, Int), (Double, Double)]
    def declareFixed(table: ComponentTable, id: String, t: Int, lo: Double, hi: Double, cost: Double): Unit =
      if maintained.contains((table.spec.name, id)) then
        if !(lo.isFinite && hi.isFinite) then
          throw new UnsupportedNetwork(
            s"maintainable ${table.spec.name} '$id' has limits $lo and $hi at snapshot " +
              s"${network.snapshots(t)}; a maintenance row multiplies them by its status, and " +
              "they have to be finite")
        maintainedLimits((table.spec.name, id, t)) = (lo, hi)
        declare(table.spec.name, id, t, Double.NegativeInfinity, Double.PositiveInfinity, cost): Unit
      else declare(table.spec.name, id, t, lo, hi, cost): Unit

    // Committable generators: unit commitment on the network (see [[Committables]]). Their
    // dispatch column is bounded by `[0, hi]` and the rest by rows against the status;
    // `Commitment.reject` has already refused what is still a different formulation.
    val committed = generators.flatMap(g => Committables.units(g).map(u => (g, u)))
    val committedBounds = mutable.Map.empty[(String, Int), (Double, Double)]

    snapshots.foreach { t =>
      // The objective weighting scales this snapshot's cost. It is not
      // decoration: a representative-period study expresses itself entirely
      // through these, and ignoring them silently rescales the objective.
      //
      // On a multi-period network it carries the period's discount factor too --
      // see `Periods.objectiveWeight`, which the price recovery divides by.
      val weight = Periods.objectiveWeight(network, t)

      // An extendable entity's limits move out of its column and into two rows
      // per snapshot, against the capacity variable. So the column itself is
      // declared unbounded here and constrained below -- PyPSA's formulation,
      // and leaving a stale `p_nom` bound on it would cap the expansion at the
      // capacity the network came with.
      generators.foreach { g =>
        g.ids.foreach { id =>
          val cost = g.valueAt("marginal_cost", id, t) * weight
          if extendable(g, id) then
            // Free when it exists, pinned to zero when it does not. The capacity
            // rows below carry the real limits, but they are *masked* by the same
            // window, so without this an extendable unit with a build year
            // generated freely before it was built -- the silent-under-price
            // direction, and the reason `Periods.reject` refused the combination
            // outright until both halves were in place.
            val (lo, hi) =
              activeBounds(g, id, t, Double.NegativeInfinity, Double.PositiveInfinity)
            declare(g.spec.name, id, t, lo, hi, cost): Unit
          else if Committables.isCommittable(g, id) then
            // Limits that are coefficients on the status, so they have to be finite (#186). A
            // `p_min_pu` above `p_max_pu` is not refused here: the rows force the unit off.
            val pNom = g.float("p_nom", id)
            val lo   = pNom * g.valueAt("p_min_pu", id, t)
            val hi   = pNom * g.valueAt("p_max_pu", id, t)
            if !(lo.isFinite && hi.isFinite) then
              throw new UnsupportedNetwork(
                s"committable generator '$id' has limits $lo and $hi at snapshot " +
                  s"${network.snapshots(t)}; a commitment row multiplies them by the unit's " +
                  "status, and they have to be finite")
            committedBounds((id, t)) = (lo, hi)
            declare(g.spec.name, id, t, 0.0, math.max(hi, 0.0), cost): Unit
          else
            val pNom     = g.float("p_nom", id)
            val (lo, hi) = activeBounds(g, id, t, pNom * g.valueAt("p_min_pu", id, t),
                                  pNom * g.valueAt("p_max_pu", id, t))
            declareFixed(g, id, t, lo, hi, cost)
        }
      }

      passive.foreach { branch =>
        branch.ids.foreach { id =>
          // A rating is symmetric and applies to apparent power; in the linear
          // model that is a bound on flow in either direction.
          //
          // Derated by `s_max_pu`, which every fixture leaves at 1.0 but an n-1
          // study does not: at the ordinary value of 0.7 a bound of plain `s_nom`
          // lets flows run 43% above the real rating.
          if extendable(branch, id) then
            val (lo, hi) =
              activeBounds(branch, id, t, Double.NegativeInfinity, Double.PositiveInfinity)
            declare(branch.spec.name, id, t, lo, hi, 0.0): Unit
          else
            val limit    = branch.float("s_nom", id) * branch.valueAt("s_max_pu", id, t)
            val (lo, hi) = activeBounds(branch, id, t, -limit, limit)
            declare(branch.spec.name, id, t, lo, hi, 0.0): Unit
        }
      }

      controllable.foreach { branch =>
        branch.ids.foreach { id =>
          val cost = branch.valueAt("marginal_cost", id, t) * weight
          if extendable(branch, id) then
            val (lo, hi) =
              activeBounds(branch, id, t, Double.NegativeInfinity, Double.PositiveInfinity)
            declare(branch.spec.name, id, t, lo, hi, cost): Unit
          else
            val pNom     = branch.float("p_nom", id)
            val (lo, hi) = activeBounds(branch, id, t, pNom * branch.valueAt("p_min_pu", id, t),
                                  pNom * branch.valueAt("p_max_pu", id, t))
            declareFixed(branch, id, t, lo, hi, cost)
        }
      }

      // Four variables per storage unit, not one. Charging and discharging are
      // separate non-negative variables because they meet the state of charge
      // through different efficiencies -- a single signed variable cannot carry
      // `· eff_store` one way and `/ eff_dispatch` the other. `spill` exists so
      // inflow that will not fit has somewhere to go; without it a unit whose
      // inflow exceeds its remaining capacity makes the LP infeasible rather
      // than merely different.
      storage.foreach { s =>
        s.ids.foreach { id =>
          // All three lower bounds are zero whether or not the unit is
          // extendable, so only the upper bounds move into rows -- which keeps
          // the columns bounded below and the problem better conditioned than
          // making them free would.
          //
          // The upper bound is set to infinity directly rather than by
          // multiplying an infinite `p_nom` by the per-unit factor. `Infinity *
          // 0.0` is NaN, so a discharge-only unit (`p_min_pu = 0`, legal in
          // PyPSA) or a snapshot where a time-varying `p_max_pu` is zero
          // produced the bound `[0.0, NaN]` and an opaque crash inside the
          // builder. The real limit is carried by the capacity rows regardless.
          val extendableUnit = extendable(s, id)
          val pNom           = s.float("p_nom", id)
          def upper(perUnit: => Double): Double =
            if extendableUnit then Double.PositiveInfinity else pNom * perUnit

          // Through `activeBounds` like every other column. PyPSA masks *all*
          // four by `c.da.active` -- `define_operational_variables` and
          // `define_spillage_variables` both pass the mask -- and `StorageUnit`
          // declares `build_year` and `lifetime` the same as a generator does.
          // Left unmasked, a unit with `build_year = 2040` discharged freely in
          // 2030 and the objective came out *below* PyPSA's, reporting
          // `Optimal`: the silent-under-price shape this module exists against.
          def bounded(component: String, hi: Double, cost: Double): Unit =
            val (lo, up) = activeBounds(s, id, t, 0.0, hi)
            declare(component, id, t, lo, up, cost): Unit

          bounded(Storage.Dispatch, upper(s.valueAt("p_max_pu", id, t)),
                  s.valueAt("marginal_cost", id, t) * weight)
          // `p_min_pu` is negative for a storage unit -- it is how far the unit
          // may run *backwards* -- so the charging bound is its negation.
          bounded(Storage.Store, upper(-s.valueAt("p_min_pu", id, t)), 0.0)
          bounded(Storage.SoC, upper(s.float("max_hours", id)),
                  s.valueAt("marginal_cost_storage", id, t) * weight)
          // Bounded by the inflow itself, so a snapshot with none gets [0, 0] --
          // which is what PyPSA's masking amounts to, without a second shape of
          // variable map to carry it.
          bounded(Storage.Spill, math.max(0.0, s.valueAt("inflow", id, t)),
                  s.valueAt("spill_cost", id, t) * weight)
        }
      }

      // Two variables per store: its energy level and one signed power. `p` is
      // deliberately unbounded -- PyPSA generates no operational constraint for
      // it, so a store's rate is limited only by its energy band and the elapsed
      // hours. Bounding it by `e_nom` is the obvious reading and is strictly
      // tighter.
      stores.foreach { store =>
        store.ids.foreach { id =>
          // Free at *both* ends when extendable, not just above. `e_min_pu` is
          // "the minimal value of `e` relative to `e_nom`" and is not restricted
          // to non-negative values, so clamping the column at zero is strictly
          // tighter than the LP being reproduced -- PyPSA leaves `Store-e` free
          // and carries both ends in rows. A StorageUnit's zero lower bound is
          // sound only because its three variables are non-negative by
          // construction, which a store's energy is not.
          val eNom = store.float("e_nom", id)
          val lo   = if extendable(store, id) then Double.NegativeInfinity
                     else eNom * store.valueAt("e_min_pu", id, t)
          val hi   = if extendable(store, id) then Double.PositiveInfinity
                     else eNom * store.valueAt("e_max_pu", id, t)
          // Both through `activeBounds`, for the reason given for the storage
          // unit above: `Store` declares `build_year` and `lifetime` too, and
          // PyPSA masks `Store-e` and `Store-p` by the activity window. The
          // energy column is the one that matters -- an unmasked store carries
          // charge across a boundary it does not exist over.
          val (eLo, eHi) = activeBounds(store, id, t, lo, hi)
          declare(Stores.Energy, id, t, eLo, eHi,
                  store.valueAt("marginal_cost_storage", id, t) * weight): Unit
          val (pLo, pHi) =
            activeBounds(store, id, t, Double.NegativeInfinity, Double.PositiveInfinity)
          declare(Stores.Power, id, t, pLo, pHi,
                  store.valueAt("marginal_cost", id, t) * weight): Unit
        }
      }

      // Each committable unit's status, start-up and shut-down, the last two at their costs.
      committed.foreach { (g, unit) =>
        Committables.declareColumns(g, unit, t, (c, id, s, lo, hi, cost) => declare(c, id, s, lo, hi, cost): Unit)
      }

      // Each maintained asset's outage status in [0, 1] and its binary start, a start pinned
      // off where its window would run past the horizon (`maint-start-horizon` upstream).
      maintained.foreach { case ((component, id), _) =>
        declare(Maintenance.statusKey(component), id, t, 0.0, 1.0, 0.0): Unit
        declare(Maintenance.startKey(component), id, t, 0.0,
                if maintenanceEnds((component, id))(t) < snapshots.size then 1.0 else 0.0, 0.0): Unit
      }

      // The tap angle of each optimised phase shifter, in degrees and at no cost, bounded by
      // `phase_shift_min` and `phase_shift_max` as `define_phase_shift_variables` bounds it.
      optimisedShift.foreach { case (id, (lo, hi)) =>
        declare(PhaseShift.Variable, id, t, lo, hi, 0.0): Unit
      }
    }

    val builder = LpProblem.builder(bounds.length)
    bounds.zipWithIndex.foreach { case ((lo, hi), i) => builder.bounds(i, lo, hi) }
    costs.zipWithIndex.foreach { (c, i) => builder.objectiveCoefficient(i, c) }

    // PyPSA charges capital cost on the whole optimal capacity and then
    // subtracts the capital cost of what already existed, so its reported
    // objective is the cost of the *change* -- negative on `ac-dc-meshed`, where
    // the optimum builds less than the network came with. Reporting the total
    // instead would be out by 21.9 million and look entirely plausible.
    if expandable.nonEmpty then builder.objectiveOffset(-Expansion.objectiveConstant(network))

    // Bus balance: everything injected at a bus must equal everything withdrawn.
    //
    // Resolved once for the whole table rather than per bus per snapshot: the
    // shift depends only on `(delay, cyclic_delay)` and the snapshot weightings,
    // and computing it costs a walk over the horizon.
    val delays = (passive ++ controllable)
      .map(table => table.spec.name -> Delays.forTable(network, table))
      .toMap

    val balanceRows = mutable.LinkedHashMap.empty[(String, Int), Int]
    val rampRows    = mutable.LinkedHashMap.empty[(String, String, Int, Ramps.Side), Int]
    var rowIndex    = 0

    // Who sits on which bus, resolved once. The loop below used to scan every entity of
    // every table at every (snapshot, bus) pair, with a column lookup per entity: O(snapshots
    // x buses x entities), about 40 M lookups and most of `build`'s time on `scigrid-de`.
    // `groupBy` and `groupMap` keep each table's own order within a bus, so every row gets
    // its terms -- and every demand its summands -- in exactly the order the scan produced,
    // and the LP is the same to the bit.
    def onBus(table: ComponentTable): Map[String, IndexedSeq[String]] =
      table.ids.groupBy(id => table.string("bus", id))
    def at(byBus: Map[String, IndexedSeq[String]], bus: String): IndexedSeq[String] =
      byBus.getOrElse(bus, IndexedSeq.empty)
    val generatorsOnBus = generators.map(g => g -> onBus(g))
    val storageOnBus    = storage.map(onBus)
    val storesOnBus     = stores.map(onBus)
    val loadsOnBus      = loadTables.map(l => l -> onBus(l))
    // A branch meets a bus at a port, and may meet the same bus at two of them.
    val branchPortsOnBus = (passive ++ controllable).map { branch =>
      val ports = Topology.branchPorts(branch)
      val byBus = branch.ids
        .flatMap(id => ports.map(port => (branch.string(port, id), (id, port))))
        .groupMap(_._1)(_._2)
      (branch, delays(branch.spec.name), byBus)
    }

    // Each one-port's term carries its `sign`, and a load's `p_set` enters as `-sign * p_set`
    // (`define_nodal_balance_constraints`, #178). The defaults, +1 and a load's -1, multiply
    // exactly, so a network that leaves `sign` alone gets the same LP to the bit.
    def signs(table: ComponentTable): Map[String, Double] =
      table.ids.map(id => id -> table.float("sign", id)).toMap
    val generatorSigns = generators.map(signs)
    val storageSigns   = storage.map(signs)
    val storeSigns     = stores.map(signs)

    snapshots.foreach { t =>
      buses.foreach { bus =>
        val terms = mutable.ArrayBuffer.empty[(Int, Double)]

        generatorsOnBus.zip(generatorSigns).foreach { case ((g, byBus), sign) =>
          at(byBus, bus).foreach { id =>
            terms += ((columns((g.spec.name, id, t)), sign(id)))
          }
        }

        // A storage unit injects what it discharges and withdraws what it
        // charges. `spill` never reaches the bus -- it is inflow leaving the
        // system unused, not power.
        storageOnBus.zip(storageSigns).foreach { (byBus, sign) =>
          at(byBus, bus).foreach { id =>
            terms += ((columns((Storage.Dispatch, id, t)), sign(id)))
            terms += ((columns((Storage.Store, id, t)), -sign(id)))
          }
        }

        // A store's `p` is already signed: positive discharges into the bus.
        storesOnBus.zip(storeSigns).foreach { (byBus, sign) =>
          at(byBus, bus).foreach { id =>
            terms += ((columns((Stores.Power, id, t)), sign(id)))
          }
        }

        branchPortsOnBus.foreach { (branch, shift, byBus) =>
          byBus.getOrElse(bus, IndexedSeq.empty).foreach { (id, port) =>
            // bus0 is where flow enters the branch, so it leaves that bus.
            // Every other port receives, scaled by that port's efficiency --
            // the difference is conversion loss, not a balance violation.
            if port == "bus0" then terms += ((columns((branch.spec.name, id, t)), -1.0))
            else
              // A delayed port receives the flow that entered earlier, so the
              // column is the *source* snapshot's while the efficiency is
              // this one's -- PyPSA shifts `p` alone and leaves `coeff`
              // indexed by the arrival. An undelayed port has itself as its
              // source, which is how everything but two fixtures reads.
              //
              // No term at all when the source is outside the horizon: a
              // non-cyclic link has nothing in flight at the start, and
              // treating that as a zero-flow arrival from snapshot 0 is the
              // one wrong reading available -- see `Delays`.
              val source = shift.get((id, port)).fold(Some(t))(_.sourceOf(t))
              source.foreach { s =>
                terms += ((columns((branch.spec.name, id, s)),
                           Topology.portEfficiency(branch, id, port, t)))
              }
          }
        }

        // Load is fixed demand, so it moves to the right-hand side. A blank cell in
        // `loads-p_set.csv` reads as NaN, and PyPSA's balance sums its one-ports with NaN
        // skipped, so that load counts as zero at that snapshot (#185). Summing it whole put
        // NaN on the right-hand side and crashed the builder, naming nothing.
        val demand = loadsOnBus.map { (loads, byBus) =>
          at(byBus, bus).map(id => -loads.float("sign", id) * loads.valueAt("p_set", id, t))
            .filterNot(_.isNaN).sum
        }.sum

        builder.equalityConstraint(terms.toSeq, demand)
        balanceRows((bus, t)) = rowIndex
        rowIndex += 1
      }
    }

    // Dispatch set points: `p_set` on a generator or a controllable branch pins that column
    // at that snapshot. See [[FixedDispatch]] for why it is a row rather than a tightened
    // bound, and for the activity mask that keeps it from inventing an infeasibility.
    //
    // Here rather than earlier because `balanceRows` above identifies the balance rows by
    // index and `Sclopf` rebuilds the model expecting those indices to hold; inserting rows
    // ahead of them would shift every one. Here rather than later because every row it emits
    // is an equality.
    FixedDispatch.constrain(
      network, columns, builder, message => throw new UnsupportedNetwork(message))

    // Commitment: each unit's transitions and the head its history fixes. Equalities.
    committed.foreach { (g, unit) =>
      Committables.transitions(g.spec.name, unit, snapshots, (c, id, t) => columns((c, id, t)), builder)
    }

    // Maintenance: the event count and each snapshot's coverage, PyPSA's
    // `define_maintenance_constraints`. Equalities, so here with the others.
    maintained.foreach { case ((component, id), outage) =>
      builder.equalityConstraint(
        snapshots.map(t => columns((Maintenance.startKey(component), id, t)) -> 1.0),
        outage.events.toDouble)
      snapshots.foreach { t =>
        builder.equalityConstraint(
          (columns((Maintenance.statusKey(component), id, t)) -> -1.0) +:
            Maintenance.covering(maintenanceEnds((component, id)), t)
              .map(s => columns((Maintenance.startKey(component), id, s)) -> 1.0),
          0.0)
      }
    }

    // Modular capacity: `capacity - size * n_mod = 0`, PyPSA's `define_modular_constraints`.
    // An equality, so here with the others ahead of the first inequality.
    expandable.foreach { (table, ids) =>
      ids.foreach { id =>
        Expansion.moduleSize(table, id).foreach { size =>
          val component = table.spec.name
          builder.equalityConstraint(
            Seq(columns((Expansion.capacityKey(component), id, Expansion.NoSnapshot)) -> 1.0,
                columns((Expansion.modulesKey(component), id, Expansion.NoSnapshot)) -> -size),
            0.0)
        }
      }
    }

    // The storage energy balance, which is the only constraint in this model
    // that couples two snapshots. Everything else is separable by snapshot; this
    // is what makes a storage network a single LP over the horizon rather than
    // one LP per snapshot.
    //
    //   soc(t) = eff_stand · soc(t-1)
    //          + eh · eff_store · p_store(t)
    //          - eh / eff_dispatch · p_dispatch(t)
    //          - eh · spill(t)
    //          + eh · inflow(t)
    //
    // with `eff_stand = (1 - standing_loss)^eh`. Written with every variable on
    // the left and the constants on the right, as an equality.
    //
    // `soc(t-1)` is the previous *active* snapshot's variable; at the first one
    // it is either the last active snapshot's (cyclic) or absent, with
    // `state_of_charge_initial` moving to the right-hand side. Those are
    // different constraint matrices, not different numbers, which is why
    // `storage-cycle` carries one unit of each.
    //
    // ==Rows over the active snapshots, not all of them==
    //
    // PyPSA adds this constraint with `mask=active` and takes the previous state
    // from `soc.where(active).ffill.roll(1).ffill`, so an inactive snapshot gets
    // no row at all and an active one reaches back past any gap. Emitting a row
    // everywhere and relying on the pinned columns is *not* the same thing: at
    // the first snapshot after a unit retires every column in the row is pinned
    // to zero, so the row collapses to `eff_stand · soc(t-1) = 0` and forces the
    // unit empty at its last active snapshot -- a constraint PyPSA does not
    // impose, making the answer dearer or infeasible with nothing to say why.
    // The same row at the *start* of a window carried `state_of_charge_initial`
    // and `inflow` on a right-hand side whose left was all zeros.
    def activeSnapshots(table: ComponentTable, id: String): IndexedSeq[Int] =
      snapshots.filter(t => Periods.activeAt(network, table, id, t))

    storage.foreach { s =>
      s.ids.foreach { id =>
        val effDispatch = (t: Int) => s.valueAt("efficiency_dispatch", id, t)
        val effStore    = (t: Int) => s.valueAt("efficiency_store", id, t)
        val cyclic      = Storage.isCyclic(s, id)
        val initial     = s.float("state_of_charge_initial", id)
        val active      = activeSnapshots(s, id)

        active.zipWithIndex.foreach { (t, i) =>
          val eh = elapsedHours(t)
          if !(effDispatch(t) > 0.0) then
            throw new UnsupportedNetwork(
              s"StorageUnit '$id' has efficiency_dispatch = ${effDispatch(t)} at snapshot $t, " +
                "which the energy balance divides by"
            )

          val standing  = s.valueAt("standing_loss", id, t)
          val effStand  = math.pow(1.0 - standing, eh)
          val terms     = mutable.ArrayBuffer.empty[(Int, Double)]

          terms += ((columns((Storage.SoC, id, t)), 1.0))
          terms += ((columns((Storage.Dispatch, id, t)), eh / effDispatch(t)))
          terms += ((columns((Storage.Store, id, t)), -eh * effStore(t)))
          terms += ((columns((Storage.Spill, id, t)), eh))

          // Four flags, one answer -- see `Cycling.previous`. `None` means the chain starts
          // here and the initial level moves to the right-hand side, which on a per-period
          // unit happens once per period rather than once per horizon.
          val previous = Cycling.previous(
            network, active, i, cyclic,
            Cycling.flag(s, "cyclic_state_of_charge_per_period", id),
            Cycling.flag(s, "state_of_charge_initial_per_period", id),
          )
          previous.foreach(p => terms += ((columns((Storage.SoC, id, p)), -effStand)))

          // Inflow is a rate, so it is energy only after multiplying by the
          // elapsed hours -- the same scaling the dispatch terms get.
          val rhs = eh * s.valueAt("inflow", id, t) + (if previous.isEmpty then initial else 0.0)
          builder.equalityConstraint(terms.toSeq, rhs)

          // A set point pins the state of charge at this snapshot. It is sparse
          // by construction -- `storage-hvdc` sets two values across 6 units and
          // 12 snapshots -- and the absent entries are NaN rather than zero,
          // which is what distinguishes "not set" from "set to empty".
          //
          // Inside the active loop for the same reason as the balance:
          // `define_fixed_operation_constraints` masks it by `active & ~isnull`,
          // so a set point at a snapshot the unit does not exist at is dropped.
          // Emitted against a column pinned to zero it would read `0 = target`
          // and make the LP infeasible -- reported as the network's problem
          // rather than as this model's.
          val target = s.valueAt("state_of_charge_set", id, t)
          if target.isFinite then
            builder.equalityConstraint(Seq(columns((Storage.SoC, id, t)) -> 1.0), target)
        }
      }
    }

    // Kirchhoff's voltage law, one constraint per independent cycle per snapshot.
    //
    // This is what makes flow a consequence of impedance rather than a free
    // variable. Bus balance alone leaves the pattern around a cycle
    // underdetermined, and where a rating binds it lets the model route around
    // the limit and undercut the true cost.
    //
    // One basis per investment period where the branches differ between periods, as PyPSA's
    // `define_kirchhoff_voltage_constraints` builds `n.cycle_matrix(investment_period=period)`
    // for each: a line built in 2040 closes a cycle in 2040 and in no earlier period, where
    // the same row would force flow along a path that is really radial. Everywhere else one
    // basis over the whole horizon, which is the same rows built once.
    val passiveTables = tablesWith(Role.PassiveBranch)
    val staged = network.isMultiPeriod && passiveTables.exists { table =>
      table.ids.exists(id => network.investmentPeriods.exists(p => !Periods.activeIn(table, id, p)))
    }
    val basisOf: Map[String, IndexedSeq[Cycle]] =
      if !staged then Map.empty
      else
        network.investmentPeriods.map { period =>
          period -> Cycles.basis(network,
            (component, id) => Periods.activeIn(network.require(component), id, period))
        }.toMap
    val wholeBasis = if staged then IndexedSeq.empty else Cycles.basis(network)
    def cyclesAt(t: Int): IndexedSeq[Cycle] =
      if staged then network.periodOf(t).flatMap(basisOf.get).getOrElse(IndexedSeq.empty)
      else wholeBasis
    val cycles = if staged then basisOf.values.flatten.toIndexedSeq.distinct else wholeBasis

    // Impedance is static, so it is computed once per branch rather than once per
    // branch per snapshot. Each lookup walks a table and reads two columns, and a
    // year-long network has 8760 snapshots.
    val impedances = cycles.flatMap { cycle =>
      cycle.terms.map { (component, id, _) =>
        (component, id) -> Cycles.impedance(network, component, id, cycle.carrier)
      }
    }.toMap

    // A cycle whose coefficients are all zero imposes nothing. Earlier this was
    // dropped to keep the matrix free of empty rows, which is a real but
    // secondary concern -- the primary one is that such a cycle leaves its flows
    // exactly as underdetermined as having no constraint at all, and the solve
    // then returns a too-cheap answer reporting Optimal. Since the condition is
    // detectable here, discarding the evidence is the one thing not to do.
    cycles.foreach { cycle =>
      if !cycle.terms.exists((component, id, _) => impedances((component, id)) != 0.0) then
        throw new UnsupportedNetwork(
          "every branch in the cycle " +
            cycle.terms.map((c, id, _) => s"$c '$id'").mkString(", ") +
            s" has zero impedance in its ${cycle.carrier} sub-network, so Kirchhoff's voltage law " +
            "would impose nothing and the flows around it would be left free"
        )
    }

    // A phase shifter's angle enters the same row, and it is the shift that makes
    // it a constant rather than a coefficient:
    //
    //   sum_l C_lk (x_l s_l + shift_l) = 0   ->   sum_l C_lk x_l s_l = -sum_l C_lk shift_l
    //
    // which is `define_kirchhoff_voltage_constraints` as PyPSA 1.3.0 writes it.
    // Before that release the row was `sum(x_l s_l) == 0` with no shift term at
    // all, so PyPSA's own optimisation ignored a shift its power flow applied,
    // and this port reproduced the omission deliberately.
    //
    // Radians, because `x_l s_l` is a per-unit angle and `phase_shift` is
    // degrees. PyPSA scales the whole row by 1e5 for conditioning; that is a
    // uniform scaling of an equality and cancels, so it is not carried here --
    // but the *ratio* between the two terms does not cancel, which is what makes
    // the conversion the thing to get right rather than a presentation detail.
    //
    // Resolved once per branch, alongside `impedances` and for the reason stated
    // there: a year-long network has 8760 snapshots, and a branch shared by two
    // cycles would otherwise be looked up twice per snapshot. `phase_shift` is
    // `static or series` in PyPSA 1.3.0, so the *value* cannot leave the snapshot
    // loop -- but the table, the schema lookup and the row lookup can, which is
    // all of the cost except the array index.
    //
    // Only a Transformer carries one. A Line has no `phase_shift` attribute at
    // all, so asking for one would throw rather than read zero.
    val shifters = cycles.flatMap { cycle =>
      cycle.terms.collect {
        case (component, id, _) if component == "Transformer" =>
          (component, id) -> network.require(component)
      }
    }.toMap

    def shiftOf(component: String, id: String, t: Int): Double =
      shifters
        .get((component, id))
        .fold(0.0)(table => math.toRadians(Branches.optionalAt(table, "phase_shift", id, t)))

    // An optimised shifter's angle is a column rather than a constant: the same coefficient,
    // `orientation · deg2rad`, on the left instead of its value on the right ([[PhaseShift]]).
    def optimised(component: String, id: String): Boolean =
      component == "Transformer" && optimisedShift.contains(id)

    snapshots.foreach { t =>
      cyclesAt(t).foreach { cycle =>
        val flows = cycle.terms.map { (component, id, orientation) =>
          (columns((component, id, t)), orientation * impedances((component, id)))
        }
        val angles = cycle.terms.collect {
          case (component, id, orientation) if optimised(component, id) =>
            (columns((PhaseShift.Variable, id, t)), orientation * math.toRadians(1.0))
        }
        val shift = cycle.terms.collect {
          case (component, id, orientation) if !optimised(component, id) =>
            orientation * shiftOf(component, id, t)
        }.sum
        builder.equalityConstraint(flows ++ angles, -shift)
      }
    }


    // A store's energy balance. Simpler than a storage unit's -- no efficiency
    // either way, no inflow, no spill -- but the sign is the thing to get right:
    //
    //   e(t) = (1 - standing_loss)^eh · e(t-1)  -  eh · p(t)
    //
    // `p` is *subtracted*, because a positive `p` is energy leaving the store for
    // the bus. Reversing it gives a store that charges when it should discharge
    // and still balances every bus at every snapshot.
    stores.foreach { store =>
      store.ids.foreach { id =>
        val cyclic  = Stores.isCyclic(store, id)
        val initial = store.float("e_initial", id)
        // Over the active snapshots, for the reason the storage balance gives:
        // `define_store_constraints` carries the identical `mask=active` and
        // `e.where(active).ffill.roll(1).ffill` treatment.
        val active  = activeSnapshots(store, id)

        active.zipWithIndex.foreach { (t, i) =>
          val eh       = elapsedHours(t)
          val effStand = math.pow(1.0 - store.valueAt("standing_loss", id, t), eh)
          val terms    = mutable.ArrayBuffer.empty[(Int, Double)]

          terms += ((columns((Stores.Energy, id, t)), 1.0))
          terms += ((columns((Stores.Power, id, t)), eh))

          val previous = Cycling.previous(
            network, active, i, cyclic,
            Cycling.flag(store, "e_cyclic_per_period", id),
            Cycling.flag(store, "e_initial_per_period", id),
          )
          previous.foreach(p => terms += ((columns((Stores.Energy, id, p)), -effStand)))

          builder.equalityConstraint(terms.toSeq, if previous.isEmpty then initial else 0.0)
        }
      }
    }

    // The terminal value, here rather than beside the other optional families at the end
    // of this method, and the position is load-bearing.
    //
    // It emits an *equality*, and `build()` sorts equalities before inequalities, so an
    // equality emitted after any inequality breaks the original-row-index ==
    // standard-form-row-index property that `Sclopf.build` checks and refuses to proceed
    // without. Every row above this point is an equality or a bound; the first
    // inequalities are the capacity-coupling rows below. Put after `HydroOps` -- which
    // emits only inequalities -- terminal value and secure dispatch could never be
    // combined, and that is exactly where it sat until this was measured.
    //
    // Its columns are declared through the builder rather than through `declare` above,
    // whose `bounds` and `costs` buffers were copied into the builder when it was
    // constructed. `columns` is still updated so `LopfResult` can read the segments back.
    def declareLate(
        component: String,
        entity: String,
        t: Int,
        lo: Double,
        hi: Double,
        cost: Double,
    ): Int =
      val index = builder.addVariable(lo, hi, cost)
      columns((component, entity, t)) = index
      index

    TerminalValue.constrain(network, snapshots, columns, declareLate, builder, terminal)

    // Here for the same reason, and it is the same hazard: the bid ladder emits an
    // equality per reservoir per snapshot, so it has to land before the first inequality
    // or every one of its rows takes a standard-form index that differs from its
    // original, which `Sclopf` refuses to proceed past.
    BidLadder.constrain(network, snapshots, columns, declareLate, builder, ladder)

    /** The left-hand side of a `primary_energy` cap: emissions-weighted generation.
      *
      * Which carrier column is charged is data, not a constant. Hardcoding `co2_emissions`
      * silently reads the wrong column -- or, since a missing column reads as zero, drops
      * every term and then drops the row.
      */
    def primaryEnergy(attribute: String, scope: IndexedSeq[Int]): Seq[(Int, Double)] =
      // PyPSA's `define_primary_energy_limit` also charges StorageUnit and Store carriers
      // that carry a non-zero intensity -- a non-cyclic unit through `state_of_charge`
      // against its initial level, a store through `e`. This port builds neither, and under
      // `<=` that only loosened the cap, which is why it went unnoticed: every golden gives
      // its battery carrier 0.0 emissions.
      //
      // `>=` and `==` remove that excuse. A missing left-hand-side term in an equality is an
      // error with no defensible sign, and in a floor it is satisfied by terms that should
      // not count towards it. So the omission is refused rather than left to loosen or
      // tighten silently, and the refusal covers `<=` too -- a cap that is wrong in the safe
      // direction is still wrong, and nothing here can say by how much.
      // Non-cyclic only. PyPSA filters `not cyclic_state_of_charge` for a StorageUnit and
      // `not e_cyclic` for a Store, because a cyclic unit returns to its starting level and
      // so has no net primary energy to charge. For one of those the generators-only row
      // this port builds IS PyPSA's row, and refusing it would reject a network that used
      // to build and agree.
      //
      // The first version of this guard scanned every emitting unit, which the comment
      // above already described correctly as "non-cyclic" -- prose and code disagreeing in
      // the same edit. `storage-hvdc` is exactly that shape (Storage 2 and Storage 4 are
      // cyclic) and escaped only because its battery carrier reads 0.0.
      val emittingStorage = IndexedSeq("StorageUnit", "Store").flatMap { component =>
        network.table(component).toIndexedSeq.flatMap { table =>
          // Matched exhaustively rather than defaulting through an `else`. The two
          // predicates read different columns -- `cyclic_state_of_charge` against
          // `e_cyclic` -- so a third component added to the list above would silently get
          // Store semantics, read a column it does not have, and come back not-cyclic for
          // every entity, over-refusing instead of failing visibly.
          val cyclic: String => Boolean = component match
            case "StorageUnit" => Storage.isCyclic(table, _)
            case "Store"       => Stores.isCyclic(table, _)
            case other =>
              throw new UnsupportedNetwork(
                s"no cyclicity predicate for component '$other' in the primary_energy " +
                  "storage scan; adding one to that list has to choose a predicate."
              )
          table.ids.filter(unit =>
            !cyclic(unit) &&
              carrierAttribute(network, table.string("carrier", unit), attribute) != 0.0)
            .map(unit => s"$component '$unit'")
        }
      }
      if emittingStorage.nonEmpty then
        throw new UnsupportedNetwork(
          s"a primary_energy constraint charges '$attribute', and " +
            emittingStorage.mkString(", ") + " carries a non-zero value for it. PyPSA " +
            "charges storage against that cap through its state of charge and this port " +
            "sums generators only, so the row it would build is not the row PyPSA builds."
        )

      // Emissions are per unit of *primary energy*, so a generator's output is divided by
      // its efficiency before being charged.
      //
      // Weighted by the `generators` column, not `objective`. PyPSA uses a different
      // weighting for the emissions sum than for cost, and they are separate columns of
      // snapshots.csv that a representative-period study sets apart on purpose. Every
      // fixture holds both at 1.0, so no comparison here can see the difference -- which is
      // exactly why it has to be read rather than assumed.
      // `scope`, not `snapshots`: a constraint carrying an `investment_period` sums over that
      // period's snapshots alone, which is PyPSA's `period_sns = sns[period_of == period]`.
      // Unscoped it is the whole horizon and the two are the same thing.
      scope.flatMap { t =>
        // `years`, not `objective`, on the period half. PyPSA scales an emissions sum by
        // how many years the period stands for -- it is a quantity of gas, not a cost to
        // discount -- while every other per-period factor in this builder is the objective
        // weighting. Two columns of one small file that are easy to swap.
        //
        // Nothing checked this until `investment-periods-discounted`: no fixture had both
        // periods and a global constraint, so the only multi-period network here reached
        // this line with a `years` of 1.0 and no emissions row to scale. That fixture's cap
        // is slack unweighted and binding weighted, so swapping the columns is now an
        // order of magnitude rather than a no-op. See `Periods.objectiveWeight` for the
        // other half: PyPSA applies *neither* column unless the solve was told to.
        val weight = network.weighting("generators", t) *
          network.periodOf(t).map(network.periodWeighting("years", _)).getOrElse(1.0)
        generators.flatMap { g =>
          g.ids.flatMap { gid =>
            val intensity  = carrierAttribute(network, g.string("carrier", gid), attribute)
            val efficiency = g.valueAt("efficiency", gid, t)
            if intensity == 0.0 || efficiency == 0.0 then None
            else Some((columns((g.spec.name, gid, t)), intensity / efficiency * weight))
          }
        }
      }

    /** The left-hand side of a transmission expansion limit.
      *
      * `sum of weight(branch) * capacity(branch)` over the '''extendable''' branches whose
      * carrier the constraint names, where `weight` is `length` for a volume limit and
      * `capital_cost` for a cost one. The two types differ in that attribute and in nothing
      * else, which is why they share a builder rather than being written twice.
      *
      * Only `Line` and `Link`, which is PyPSA's own scope: a transmission limit is about the
      * wires, and a generator's capacity is not transmission however it is carriered.
      *
      * [[Expansion.capitalCost]], which is the annuitised cost '''without''' `fom_cost`, so
      * a network setting `fom_cost` has a cost limit that disagrees with its own objective
      * about what a branch costs to build. That is upstream's behaviour --
      * `define_transmission_expansion_cost_limit` weights by `c.capital_cost`
      * (`global_constraints.py:935`), which is the property at `components.py:1151` and
      * passes `fom_cost=None` -- and this is a port, so it is reproduced rather than
      * corrected.
      *
      * It read the raw column until a review caught it, and the comment above said that was
      * upstream's behaviour. Half right: the property does leave out `fom_cost`, and it also
      * '''annuitises'''. The two agreed only while an annuitised `overnight_cost` was
      * refused, and the commit that lifted that refusal fixed one of the two call sites.
      * `capital_cost` defaults to 0.0, so on an extendable branch priced by `overnight_cost`
      * every coefficient here was zero and the row became the vacuous `0 <= limit` --
      * unlimited transmission build, reported `Optimal`. `tx-cost-annuitised` is the
      * fixture.
      *
      * ==The per-period weighting, which used to be unreachable and is not==
      *
      * The '''cost''' limit scales each branch's `capital_cost` by the sum of the `objective`
      * weightings of the periods it is active in -- `comp_weights = active @ period_weighting`
      * -- and the '''volume''' limit does not. So this builder's two callers differ in more
      * than which attribute they weight by, and the difference is live rather than
      * hypothetical: the comment here used to say the weighting was "unreachable, expansion
      * across investment periods is a refused gap", which stopped being true the moment that
      * refusal was lifted. A missing weighting is a cost limit measured in the wrong units,
      * and on `tx-cost-periods` it is the difference between building 84 MW of one corridor
      * and 100 of it.
      *
      * Only where the constraint is '''unscoped''', and that is upstream's own branch rather
      * than an optimisation: a constraint naming a period sets `weights = 1`, because its row
      * is about that one period and there is nothing to sum over. Which makes the scoped
      * answer on that fixture identical to the unweighted unscoped one -- 13,737.5 against
      * 13,750 -- so the two readings are separated by the mutation rather than by arithmetic.
      *
      * The factor is [[Expansion.costWeight]], the same one the objective charges capital
      * with, which is why there is no second definition of it here.
      *
      * Non-extendable branches contribute nothing, and that is not an omission. Their
      * capacity is a constant, so including them would compare a fixed number against the
      * right-hand side -- PyPSA limits what is '''built''', not what exists.
      */
    def transmissionLimit(
        id: String,
        carrierList: String,
        weightAttribute: String,
        scope: Option[String],
    ): Seq[(Int, Double)] =
      // A comma-separated list, as PyPSA writes it, with brackets stripped and each entry
      // trimmed. PyPSA applies `re.sub("[\\[\\]\\(\\)]", "", s)` per entry for a
      // reason: the field is commonly written as a Python list literal, so `"[AC, DC]"` is
      // an ordinary thing to find in a file. Splitting that without stripping yields
      // `"[AC"` and `"DC]"`, which match nothing -- and under `<=` with a non-negative
      // constant that is accepted as vacuous, so the port would return a cheaper objective
      // than PyPSA for a row PyPSA builds and binds.
      val carriers = carrierList
        .split(",").map(_.filterNot("[]()".contains(_)).trim).filter(_.nonEmpty).toSet
      IndexedSeq("Line", "Link").flatMap { component =>
        network.table(component).toIndexedSeq.flatMap { table =>
          table.ids.filter { branch =>
            Expansion.isExtendable(table, branch) &&
              carriers.contains(table.string("carrier", branch)) &&
              // PyPSA's `filter_by_active_assets(ext_i, period_filter)`, where
              // `period_filter` is the constraint's own period when it has one and
              // otherwise *every* period the snapshots carry -- and a list of periods means
              // "active in any of them". So an unscoped limit on a multi-period network
              // still drops a branch that exists in no period at all, which is not the same
              // as the unfiltered reading `tech_capacity_expansion_limit` uses for its own
              // unscoped case. The two differ only on an asset active in no declared
              // period, which no sane network carries; they are written apart anyway,
              // because "indistinguishable on the fixtures" is how the last three
              // divergences got in.
              (scope match
                case Some(period) => Periods.activeIn(table, branch, period)
                case None         =>
                  !network.isMultiPeriod ||
                    network.snapshotPeriods.distinct.exists(Periods.activeIn(table, branch, _)))
          }.map { branch =>
            // Refused rather than emitted. A NaN `length` or `capital_cost` becomes a NaN
            // coefficient in the constraint matrix and surfaces hundreds of lines away as an
            // anonymous row, which is the failure `TerminalValue` and `Stability` already
            // refuse by name. `Expansion.periodizedCost` substitutes zero instead, and that
            // is right for an objective -- a cost nobody can price is not a cost -- and
            // wrong here, where dropping a branch from a limit silently changes what the
            // limit means.
            val weight =
              if weightAttribute == "capital_cost" then Expansion.capitalCost(network, table, branch)
              else table.float(weightAttribute, branch)
            // The cost limit's per-period factor, and the cost limit's alone. `costWeight`
            // is 1.0 on a flat index, so this is a no-op there; on a multi-period network it
            // is the sum of the `objective` weightings of the periods the branch is active
            // in. A scoped constraint gets no factor at all, which is upstream's
            // `weights = 1`.
            val periodFactor =
              if weightAttribute == "capital_cost" && scope.isEmpty then
                Expansion.costWeight(network, table, branch)
              else 1.0
            val scaled = weight * periodFactor
            // Tested on `scaled` and not on `weight`, because `scaled` is what reaches the
            // matrix. The guard was written before the per-period factor existed and kept
            // testing the attribute alone afterwards, so the factor sat outside the very
            // check whose comment above says it exists to stop a NaN becoming "an anonymous
            // row".
            //
            // Defence in depth, and unreachable from a file as things stand: `Periods.reject`
            // refuses a non-finite period weighting before this block is built, and
            // `costWeight` is a sum of those weightings, so there is no network where the
            // factor is non-finite and the weightings are not. Reverting this to test `weight`
            // is therefore an EQUIVALENT MUTANT -- measured, no test fails. It is kept
            // because the guard's own comment claims a property of the coefficient it emits,
            // and a claim that is only true because something else happens first is the
            // reasoning the schema sweep was built to stop trusting.
            if !scaled.isFinite then
              throw new UnsupportedNetwork(
                s"global constraint '$id' weights $component '$branch' by " +
                  s"'$weightAttribute' = $weight" +
                  (if periodFactor != 1.0 then s", times a per-period factor of $periodFactor"
                   else "") +
                  s", which gives $scaled. A non-finite weight cannot be a coefficient."
              )
            columns((Expansion.capacityKey(component), branch, Expansion.NoSnapshot)) -> scaled
          }
        }
      }

    // Global constraints -- an emissions cap, typically. Ignoring one is not
    // conservative: it drops a restriction, so the answer comes out cheaper than
    // the real network's, and the "objective is a lower bound on PyPSA's" test
    // that guarded the Kirchhoff work would have passed for exactly that reason.
    // A dropped constraint and a missing constraint are indistinguishable to an
    // inequality.
    //
    // Emitted HERE, between the last equality and the first inequality, rather than at the
    // end of this builder where it used to sit. A constraint whose sense is `==` is an
    // equality, and an equality emitted after any inequality takes a standard-form index
    // that differs from its original -- which `Sclopf.build` refuses to proceed past. While
    // only `<=` was supported the old placement was safe; the moment `==` became legal it
    // stopped being, and `ac-dc-co2` is a network `SclopfSuite` already runs.
    network.table("GlobalConstraint").foreach { constraints =>
      // Equalities first, then everything else -- and this is a second ordering rule on top
      // of where the block sits, not the same one twice.
      //
      // Moving the block between the last equality and the first inequality is necessary and
      // was not sufficient: inside it the constraints were walked in file order, so a
      // network carrying a `<=` cap ahead of an `==` target emitted an inequality and then
      // an equality, and `build()` swapped them. Measured on `ac-dc-txvolume-exact`, which
      // inherits `ac-dc-meshed`'s `co2_limit` and adds an `==` of its own: original row 110
      // mapped to `Negated(111)` and 111 to `Direct(110)`.
      //
      // One consequence worth stating because the comment here first claimed the opposite:
      // refusals now fire in EMISSION order, not file order. Given a `<=` row with an
      // unsupported `type` listed ahead of an `==` row with a bad `carrier_attribute`, the
      // second is reported first. Validating everything in file order and emitting in a
      // second pass would restore it, at the cost of two walks for a diagnostic ordering no
      // test depends on -- so the behaviour stands and the comment now describes it.
      // A constraint's own `investment_period`, as a NUMBER.
      //
      // `investment_period` is a Float column in the schema and `ComponentTable.string`
      // throws `IllegalArgumentException` on a numeric column, so reading it as text is not a
      // style choice -- it is the defect the refusal this replaces actually had. That refusal
      // called `constraints.string("investment_period", id)`, which meant a genuinely scoped
      // constraint died with "investment_period is Float, not a string" rather than with the
      // refusal's own message, naming neither the constraint nor the gap. It still stopped
      // the build, so the failure was loud rather than silent, and nothing tested it either
      // way: no fixture had both periods and a scoped constraint.
      //
      // NaN is unscoped, which is PyPSA's own `np.isnan(glc.investment_period)`, and is also
      // what an absent column reads as through the schema default.
      def rawScope(id: String): Option[Double] =
        val raw = constraints.float("investment_period", id)
        if raw.isNaN then None else Some(raw)

      // Resolved against the periods the SNAPSHOTS carry, by value rather than by spelling.
      // A CSV round-trip writes this column as `2040.0` while `investment_periods.csv` writes
      // the period as `2040`, so matching the two as text matches nothing -- every scoped
      // constraint would be skipped as naming an absent period and the answer would come out
      // cheaper. The label returned is the network's own spelling, which is what
      // `Periods.activeIn` and `periodOf` compare against.
      def resolveScope(raw: Double): Option[String] =
        network.snapshotPeriods.distinct.find(_.trim.toDoubleOption.contains(raw))

      // A scope on a network with no periods is refused, and that is PyPSA's own behaviour
      // rather than a choice: both `define_primary_energy_limit` and
      // `define_operational_limit` read `periods`, which is bound only inside
      // `if n._multi_invest`, so the solve dies with
      // `UnboundLocalError: cannot access local variable 'periods'`. Measured, not inferred.
      constraints.ids.foreach { id =>
        rawScope(id).foreach { raw =>
          if !network.isMultiPeriod then
            throw new UnsupportedNetwork(
              s"global constraint '$id' is scoped to investment period '$raw', but the " +
                "network's snapshots carry no periods. PyPSA raises UnboundLocalError on " +
                "exactly this, having bound its period index only under " +
                "multi_investment_periods, so there is no answer to agree with."
            )
        }
      }

      // Skipped entirely, not built over nothing. PyPSA's `elif glc.investment_period in
      // periods: ... else: continue` -- a constraint naming a period the horizon does not
      // cover contributes no row at all, which is a different outcome from the empty
      // left-hand side the emptiness branch below handles: that one refuses `>=` and `==`,
      // and this one must not, because upstream builds nothing either way.
      val inHorizon = constraints.ids.filter(id => rawScope(id).forall(resolveScope(_).isDefined))

      val ordered = inHorizon.sortBy(id => if constraints.string("sense", id) == "==" then 0 else 1)
      ordered.foreach { id =>
        val sense     = constraints.string("sense", id)
        val constant  = constraints.float("constant", id)
        val kind      = constraints.string("type", id)
        val attribute = constraints.string("carrier_attribute", id)
        val scope     = rawScope(id).flatMap(resolveScope)
        // The snapshots a scoped row sums over, which is the whole horizon when unscoped.
        val scopedSnapshots: IndexedSeq[Int] = scope match
          case None         => snapshots.toIndexedSeq
          case Some(period) => snapshots.filter(t => network.periodOf(t).contains(period)).toIndexedSeq

        // `type` selects an entirely different left-hand side in PyPSA. Assuming one would
        // take an `operational_limit` capping a carrier's *energy* and build it as an
        // emissions-weighted sum over every emitting generator: a different constraint
        // wearing the same right-hand side, returning Optimal.
        // `operational_limit` carries a constant on its LEFT-hand side -- the initial
        // storage levels its depletion is measured from -- and `LpBuilder` takes terms and a
        // bound with nowhere to put one. So the match yields the constant alongside the
        // terms and the right-hand side below subtracts it. The other three types have no
        // left constant and return zero, which is the same row.
        val (terms, leftConstant) = kind match
          case "primary_energy"                      => (primaryEnergy(attribute, scopedSnapshots), 0.0)
          case "operational_limit"                   =>
            OperationalLimit.terms(
              network, scopedSnapshots, columns, id, attribute,
              message => throw new UnsupportedNetwork(message),
            )
          case "transmission_volume_expansion_limit" =>
            (transmissionLimit(id, attribute, "length", scope), 0.0)
          case "transmission_expansion_cost_limit"   =>
            (transmissionLimit(id, attribute, "capital_cost", scope), 0.0)
          case "tech_capacity_expansion_limit"       =>
            // The `bus` column is optional and read as absent when blank: a CSV round-trip
            // writes an unset `bus` as the empty string rather than leaving the column out,
            // and PyPSA's own `glc.get("bus") or None` treats it the same way. A literal
            // "nan" arrives the same way from a netCDF round-trip.
            val busColumn =
              if constraints.static.contains("bus") then constraints.string("bus", id).trim
              else ""
            val named =
              if busColumn.isEmpty || busColumn.toLowerCase == "nan" then "" else busColumn
            if named.nonEmpty && !network.table("Bus").exists(_.ids.contains(named)) then
              throw new UnsupportedNetwork(
                s"global constraint '$id' is scoped to bus '$named', which the network does " +
                  "not have. PyPSA raises a KeyError selecting it; here the scope would " +
                  "match nothing, the row would be dropped and a cap on buildable capacity " +
                  "would silently not apply."
              )
            (TechCapacityLimit.terms(network, columns, attribute, named, scope), 0.0)
          case other =>
            throw new UnsupportedNetwork(
              s"global constraint '$id' has type '$other'; this port implements " +
                "primary_energy, operational_limit, tech_capacity_expansion_limit, " +
                "transmission_volume_expansion_limit and transmission_expansion_cost_limit"
            )

        // A named column that is not there at all is an error whatever the sense, and that
        // is separate from the emptiness branch below.
        //
        // `carrierAttribute` returns 0.0 both for "this carrier's value is zero" and for
        // "that column does not exist", so a misspelled `carrier_attribute` dropped every
        // term, dropped the row, and returned the unconstrained -- cheaper -- optimum.
        // PyPSA indexes the column directly and raises `KeyError`. The first version of this
        // guard accepted it under `<=`, and the suite had a test pinning that as correct,
        // which is how a silent divergence acquires a certificate.
        //
        // Only the absent case. A column that exists and is all zero is PyPSA's own
        // skip-the-constraint path -- but it is left alone here only under `<=`, because the
        // emptiness branch below refuses `>=` and `==` over no terms where PyPSA's
        // `if emissions.empty: continue` solves. That is the deliberate loud-refusal choice
        // this port makes elsewhere, and it is listed in NOTES.md as a divergence rather
        // than described here as agreement.
        if kind == "primary_energy" && !network.table("Carrier")
            .exists(t => t.spec.attribute(attribute).isDefined || t.static.contains(attribute))
        then
          throw new UnsupportedNetwork(
            s"global constraint '$id' charges '$attribute', which no Carrier column " +
              "defines. PyPSA raises on that rather than building a row over nothing; " +
              "here it would silently drop every term and report a cheaper optimum."
          )

        // The right-hand side, guarded for the same reason the branch weights are. A NaN
        // reaches `LpBuilder.constraint`, whose `require(lo <= hi)` is false for NaN, and
        // the build dies as "constraint has empty range [NaN, NaN]" -- naming neither the
        // constraint nor the column. Reproduced on all three senses before this was added.
        if !constant.isFinite then
          throw new UnsupportedNetwork(
            s"global constraint '$id' has constant $constant; a non-finite right-hand side " +
              "cannot be a row."
          )

        // The sense is validated before the emptiness branch below, so an unsupported sense
        // over an empty left-hand side reports the sense rather than "a claim about
        // nothing" -- which named the wrong problem and sent the reader to the wrong column.
        if !Set("<=", ">=", "==").contains(sense) then
          throw new UnsupportedNetwork(
            s"global constraint '$id' has sense '$sense'; PyPSA writes '<=', '>=' or '=='"
          )

        // A row over nothing is not satisfied, it is a claim about components that are not
        // there -- and the senses differ on what that means. `<=` over no terms is
        // `0 <= constant`, vacuous for a non-negative cap and therefore harmless; `>=` and
        // `==` over no terms are claims that can be false, and dropping those silently is
        // how a carrier typo turns a binding requirement into an unconstrained run.
        // Moved to the right, which is where a left-hand constant belongs. Computed after
        // the finiteness guard on `constant` above so that a NaN right-hand side is still
        // reported as the right-hand side rather than as a storage level.
        val bound = constant - leftConstant

        //
        // Tested on `bound` and not on `constant`, because with a left-hand constant the row
        // over no terms is `0 sense bound`. An `operational_limit` whose only matching asset
        // is a storage unit active at no snapshot has no terms and a non-zero constant, and
        // judging its vacuity by the file's right-hand side would drop a cap that the
        // initial level already violates -- the cheaper-than-the-truth direction.
        if terms.isEmpty then
          if sense != "<=" || bound < 0.0 then
            throw new UnsupportedNetwork(
              s"global constraint '$id' of type '$kind' matches no component, so " +
                s"'$sense $bound' is a claim about nothing. Its carrier_attribute is " +
                s"'$attribute'" +
                (if leftConstant != 0.0 then
                   s", and the $leftConstant on its left-hand side came from an asset " +
                     "that exists at no snapshot."
                 else ".")
            )
          else ()
        else
          sense match
            case "<=" => builder.lessThan(terms, bound)
            case ">=" => builder.greaterThan(terms, bound)
            case "==" => builder.equalityConstraint(terms, bound)
            // Unreachable: the sense was validated above. Spelled out rather than left to a
            // `MatchError`, which would name neither the constraint nor the column.
            case other =>
              throw new UnsupportedNetwork(
                s"global constraint '$id' has sense '$other'; PyPSA writes '<=', '>=' or '=='"
              )
      }
    }

    // Growth limits, which are inequalities and so belong here rather than inside the block
    // above: that block emits an equality whenever a constraint's sense is `==`, and every
    // equality has to precede every inequality or `Sclopf.build` refuses the model. Driven by
    // `carriers.csv` rather than by a `global_constraints.csv` row, which is why it is a call
    // of its own and not another `type` in the match.
    GrowthLimit.constrain(
      network, columns, builder, message => throw new UnsupportedNetwork(message))

    // Per-bus capacity limits by carrier, from `nom_min_<carrier>`/`nom_max_<carrier>` bus
    // columns (#187). Inequalities only, so here with the growth limits, and from the bus
    // table rather than `global_constraints.csv`, as theirs are from `carriers.csv`.
    BusCarrierLimit.constrain(
      network, columns, builder, message => throw new UnsupportedNetwork(message))

    // Commitment: the limits scaled by the status, and the minimum up and down times.
    committed.foreach { (g, unit) =>
      Committables.limits(g.spec.name, unit, snapshots, (c, id, t) => columns((c, id, t)),
                          t => committedBounds((unit.id, t)), builder)
    }

    // A maintained asset's limits, `lo · (1 - α·m) <= p <= hi · (1 - α·m)` with `α` its
    // `maintenance_pu`: PyPSA's fixed-asset rows with the outage term added. Inequalities, so
    // here after the last equality.
    maintainedLimits.foreach { case ((component, id, t), (lo, hi)) =>
      val alpha  = maintained((component, id)).fraction
      val p      = columns((component, id, t))
      val status = columns((Maintenance.statusKey(component), id, t))
      builder.lessThan(Seq(p -> 1.0, status -> alpha * hi), hi)
      builder.greaterThan(Seq(p -> 1.0, status -> alpha * lo), lo)
    }

    // Voltage-angle limits, `v_ang_max`, as two rows on each AC line's and transformer's flow
    // (#183); see `AngleLimit`. Inequalities, so here after the last equality and not beside the
    // Kirchhoff rows whose reactance they share: there, the store balance and any `==` global
    // constraint after them took standard-form indices that differ from their original rows,
    // and `Sclopf.build` refused the model as misindexed (review job 3431).
    AngleLimit.constrain(network, snapshots, (component, id, t) => columns((component, id, t)),
                         builder, optimisedShift.contains)

    // Last of the families, and that ordering is now load-bearing rather than incidental.
    // `Stability` emits only inequalities, and the global-constraint block above emits an
    // equality whenever a constraint's sense is `==`. Every equality has to precede every
    // inequality or `Sclopf.build` refuses the model, so the block goes above this call and
    // not below it.
    //
    // The comment here used to say the opposite -- that because `Stability` emits no
    // equality its position could not matter. That was true of `Stability` in isolation and
    // false of the pair: with a `==` cap and a stability config, original rows 110-113 of
    // `ac-dc-txvolume-exact` came back misindexed. `Stability`'s own suite could not see it
    // and neither could `GlobalConstraintSuite`, because each builds without the other.
    Stability.constrain(network, snapshots, columns, declareLate, builder, stability)



    // Capacity coupling, two rows per extendable entity per snapshot. This is
    // where an expansion model differs from a dispatch one: the operational
    // limits are no longer constants in the column bounds but multiples of a
    // variable.
    //
    //   min_pu · capacity  <=  dispatch  <=  max_pu · capacity
    //
    // Emitted *after every equality block* -- bus balance, storage energy
    // balance, state-of-charge set points and Kirchhoff -- and not merely after
    // the balances. `LpBuilder.build` hoists all equalities to the front, so an
    // inequality emitted in between shifts every later equality's standard-form
    // index and breaks the row-by-row copy `Sclopf` performs. That copy requires
    // each original row to map to the standard-form row of the *same* index;
    // balances-first is necessary for it and not sufficient. Putting these rows
    // in the middle made `Sclopf.build` fail on any extendable network with a
    // cycle -- which is every extendable network worth running it on.
    expandable.foreach { (table, ids) =>
      val component = table.spec.name
      val capacity  = Expansion.capacityKey(component)
      ids.foreach { id =>
        val cap = columns((capacity, id, Expansion.NoSnapshot))
        // Only where the asset exists, which is PyPSA's `mask=active` on both
        // rows of `define_operational_constraints_for_extendables`. Pinning the
        // column to zero is not enough on its own: the lower row then reads
        // `0 - p_min_pu * cap >= 0`, so a must-run unit absent from one period
        // would force its *capacity* to zero over the whole horizon. The column
        // bound and this mask are two halves of one thing.
        snapshots.filter(Periods.activeAt(network, table, id, _)).foreach { t =>
          Expansion.operationalBounds(table, id, t).foreach { (variable, minPu, maxPu) =>
            val column = columns((variable, id, t))
            // `lessThan`/`greaterThan` rather than a range row: the base model's
            // rows are copied one-for-one by `Sclopf`, which a range row -- one
            // original row becoming two -- would break.
            if maxPu.isFinite then builder.lessThan(Seq(column -> 1.0, cap -> -maxPu), 0.0)
            if minPu.isFinite then builder.greaterThan(Seq(column -> 1.0, cap -> -minPu), 0.0)
          }
        }
      }
    }

    // Ramp limits and energy budgets. Both are inequalities, and both belong
    // after every equality block for the reason the capacity rows above give:
    // `LpBuilder.build` hoists equalities to the front, so an inequality emitted
    // among them shifts every later equality's standard-form index and breaks
    // the row-by-row copy `Sclopf` performs.
    //
    // Ramp rows are the first rows here to reference two snapshots of the same
    // variable. Everything else in this model is either within one snapshot or,
    // in the storage balances, a chain the builder already emits per snapshot --
    // so nothing about the column layout had to change to carry them.
    (generators ++ controllable).foreach { table =>
      val component = table.spec.name
      Ramps.constrain(
        table,
        snapshots,
        (id, t) => columns((component, id, t)),
        id =>
          if extendable(table, id) then
            Some(columns((Expansion.capacityKey(component), id, Expansion.NoSnapshot)))
          else None,
        builder,
        (id, t, side, row) => rampRows((component, id, t, side)) = row,
        t => t > snapshots.head && network.periodOf(t) != network.periodOf(t - 1),
      )
    }

    // The same tables the ramp rows sweep, not just `generators`. PyPSA hardcodes
    // Generator here and no other class declares the attributes, so this changes
    // nothing today -- `EnergySum.constrain` returns immediately for a spec
    // without them. It is written this way so the module's claim to be driven by
    // the schema rather than by a component name is actually true at the call
    // site, which it was not when the call was `generators.foreach`.
    (generators ++ controllable).foreach { table =>
      val component = table.spec.name
      EnergySum.constrain(table, network, snapshots, (id, t) => columns((component, id, t)), builder)
    }


    // Last, and deliberately: these are operational limits laid over a finished
    // dispatch problem, which is where PyPSA puts them too -- an
    // `extra_functionality` callback runs against the model the rest of the
    // formulation already built. Nothing above it needs to know they exist.
    HydroOps.constrain(network, snapshots, columns, builder, hydro)

    val (problem, translation) = builder.build()
    // No column count travels with the map: `Sclopf` reads it from `base.problem`, so
    // there are no two copies to diverge.
    val integers = columns.collect {
      case ((component, _, _), index)
          if component.endsWith("-n_mod") || component.endsWith(Maintenance.StartSuffix) ||
            component.endsWith(Committables.StatusSuffix) => index
    }.toSet
    Model(problem, translation, VariableMap(columns.toMap, balanceRows.toMap, rampRows.toMap), integers)

  /** The solver parameters a solve here uses when none are given: Prima's defaults, with the
    * restarted Halpern method (`PdhgMethod.Halpern`, opt-in since Prima 0.5.0) in place of the
    * averaged one.
    *
    * Measured on `scigrid-de` (oluies/prima#38): 1.47 times as fast at 1e-4 on one thread and
    * about 2.5 at 1e-6, from 0.47 to 0.80 times the iterations at 0.85 times the cost of each,
    * and ending closer to HiGHS's objective at both tolerances. Pass `PdhgParams.default` for
    * the averaged method.
    */
  val defaultParams: PdhgParams = PdhgParams.default.copy(method = PdhgMethod.Halpern)

  /** Solve, and map the answer back onto component names.
    *
    * The result holds the '''expanded''' network — the one the model was built
    * from — so an accessor reading a branch's impedance back sees what the
    * constraints used rather than the `x = 0` a typed line carries in its file.
    */
  def solve(input: Network, params: PdhgParams = defaultParams): LopfResult =
    solveWith(input, Families.none, Pdhg.Solver(params), Some(params))

  /** The same solve, with some of the optional constraint families applied. */
  def solve(input: Network, families: Families, solver: LpSolver): LopfResult =
    solveWith(input, families, solver, None)

  /** Linear where the model is, and by branch-and-bound where it has integer columns.
    *
    * A modular capacity ([[Expansion.moduleSize]]) and a maintenance start ([[Maintenance]])
    * make integer columns. Branch-and-bound
    * is Prima's, so it needs Prima's parameters: a solve given some other [[LpSolver]] is
    * refused rather than quietly solved by a backend the caller did not choose. Its node LPs
    * use `params` as given, so Halpern by default. On `ac-dc-meshed` with every generator in
    * 100 MW modules (oluies/prima#104) it left fewer nodes unproven than the averaged method,
    * though neither is reliable there yet. (`UnitCommitment`'s own default stays averaged, on
    * its own measurement; see #221.)
    *
    * Use a tolerance of 1e-6 or tighter. At 1e-4 the point branch-and-bound called optimal on
    * that network broke a row by 0.2 MW, and HiGHS found its choice of modules infeasible.
    * Only an `Optimal` status is a proven answer: up to Prima 0.6.2 a `Feasible` search could
    * report a closed gap that was not closed, because a node given up without a verdict was
    * left out of the bound (fixed in 0.7.0). A `Feasible` result is mapped to `IterationLimit`
    * here, never to `Optimal`. For a modular network of that size, HiGHS is the better solver,
    * or at least a check.
    *
    * The result is PyPSA's for a mixed-integer solve: the incumbent, its objective, and every
    * dual 0 -- linopy records a MIP's bus prices as 0, having none to read.
    */
  private def solveWith(
      input: Network,
      families: Families,
      solver: LpSolver,
      params: Option[PdhgParams],
  ): LopfResult =
    val expanded = StandardTypes.expand(input)
    val network  = Active.only(expanded)
    val model    = build(network, families)
    val solution =
      if model.integers.isEmpty then solver.solve(model.problem)
      else
        val lp = params.getOrElse(throw new UnsupportedNetwork(
          "the network has modular capacity, so its problem is mixed-integer and is solved by " +
            "Prima's branch-and-bound; call Lopf.solve(network, params) rather than naming an " +
            "LpSolver"))
        val milp = BranchAndBound.solve(model.problem, model.integers, BnbParams(lp = lp))
        asLpSolution(milp, model.problem)
    LopfResult(network, model, solution, Active.inactive(expanded))

  /** A branch-and-bound result in the shape a [[LopfResult]] reads: no duals, as PyPSA has none. */
  private def asLpSolution(milp: MilpSolution, problem: LpProblem): LpSolution =
    val status = milp.status match
      case MilpStatus.Optimal         => SolveStatus.Optimal
      case MilpStatus.Infeasible      => SolveStatus.PrimalInfeasible
      case MilpStatus.Unbounded       => SolveStatus.DualInfeasible
      case MilpStatus.Feasible        => SolveStatus.IterationLimit
      case MilpStatus.NoSolutionFound => SolveStatus.IterationLimit
    LpSolution(
      status = status,
      primal = milp.primal,
      dual = IArray.fill(problem.numConstraints)(0.0),
      reducedCosts = IArray.fill(problem.numVariables)(0.0),
      objectiveValue = milp.objectiveValue,
      dualObjectiveValue = milp.bestBound,
      iterations = milp.nodesExplored,
      restarts = 0,
      solveTimeMillis = milp.solveTimeMillis,
      kkt = KktError(Double.NaN, Double.NaN, milp.objectiveValue, milp.bestBound),
    )

  /** The same solve, with the backend chosen by the caller.
    *
    * The model is a linear program and nothing about it is Prima's: ojAlgo and
    * OR-Tools solve it as well, and on a degenerate network they will report a
    * different point of the same optimal dual face, which is worth being able
    * to see rather than having to argue about. Naming the solver here rather
    * than reaching for `Pdhg` inside is the whole of what makes that possible.
    *
    * The overload above stays because a `PdhgParams` is the more common thing
    * to want to change, and routing it through an `LpSolver` would mean
    * constructing one to adjust a tolerance.
    */
  def solve(input: Network, solver: LpSolver): LopfResult =
    solve(input, Families.none, solver)

  /** Reject component classes the builder does not model.
    *
    * Silently dropping a component is the worst available outcome: the LP stays
    * feasible and returns a plausible dispatch for a network that is not the one
    * given. A ShuntImpedance draws power and a Process converts it, and neither
    * is built here.
    */
  private def rejectUnhandled(network: Network): Unit =
    val handled = Set("Generator", "Load", "Line", "Transformer", "Link", "Bus",
                      "Carrier", "GlobalConstraint", "SubNetwork", "LineType",
                      "TransformerType", "Shape", "StorageUnit", "Store")
    val unhandled = network.tables.values.filter(t => t.size > 0 && !handled.contains(t.spec.name))
    if unhandled.nonEmpty then
      throw new UnsupportedNetwork(
        s"network contains unmodelled component(s): " +
          unhandled.map(t => s"${t.spec.name} (${t.size})").mkString(", ")
      )

  /** Refuse a snapshot weighting that cannot be a coefficient.
    *
    * `snapshots.csv` carries three weighting columns and this model reads all three:
    * `objective` multiplies every cost and divides every nodal price, `stores` is the elapsed
    * hours of a snapshot and so scales every storage and store balance row, and `generators`
    * weights an emissions sum and an operational limit. A non-finite value in any of them
    * reaches a coefficient.
    *
    * It '''is''' caught without this, and loudly — but anonymously, which is the whole reason
    * the check exists. Measured on `operational-limit` with each column emptied in turn:
    *
    * {{{
    * objective   ->  objective coefficient 0 is not finite: NaN
    * stores      ->  constraint has empty range [NaN, NaN]
    * generators  ->  entry at (12, 0) is not finite: NaN
    * }}}
    *
    * Not one of those names the snapshot, the column or the file, which is the failure
    * `TerminalValue` and `Stability` already refuse by name and the one the transmission
    * limit's own weight guard exists for.
    *
    * Reachable because the reader got stricter, not in spite of it. `CsvReader.parseWeighting`
    * used to read an unparseable cell as 1.0, and pandas writes a NaN weighting as an
    * '''empty cell''' — so such a network silently became "no weighting" instead. Reading it
    * faithfully is right, and it moved the diagnosis from a wrong answer to an anonymous
    * crash; this is the other half of that change.
    *
    * Only the three kinds this model reads. `snapshots.csv` can carry others, and a network
    * with a weighting nothing here consumes is one PyPSA solves — refusing it would be the
    * over-refusal `max_relative_growth` already taught. And unlike the period weightings,
    * this runs on '''every''' network: a flat index has snapshot weightings too, which is
    * exactly what `Periods.reject` cannot check, since it returns early without periods.
    */
  private def rejectSnapshotWeightings(network: Network): Unit =
    Seq("objective", "stores", "generators").foreach { kind =>
      network.snapshots.indices.foreach { t =>
        val weighting = network.weighting(kind, t)
        if !weighting.isFinite then
          throw new UnsupportedNetwork(
            s"snapshot ${network.snapshotLabel(t)} has a $kind weighting of $weighting. " +
              (kind match
                case "objective" =>
                  "It multiplies every cost at that snapshot and divides its nodal price"
                case "stores" =>
                  "It is the elapsed hours of that snapshot, so it scales every storage and " +
                    "store balance row there"
                case _ =>
                  "It weights the emissions sum and the operational limit at that snapshot") +
              ", so a non-finite one cannot be a coefficient. An empty cell is what pandas " +
              "writes for a NaN weighting."
          )
      }
    }

  /** Reject a component whose bus does not exist.
    *
    * A branch with a stale endpoint contributes a term at only its valid end, so
    * its flow becomes a free source or sink bounded only by its rating and the
    * objective comes out cheaper than the real network's. A generator or load
    * with a bad bus simply vanishes. Both stay feasible, and a dropped load makes
    * the answer cheaper with no diagnostic -- so this is loud, matching
    * `Topology.danglingReferences`, which the model layer already made throw.
    */
  private def rejectDanglingBuses(network: Network): Unit =
    Topology.danglingBusReferences(network).headOption.foreach { (component, id, port, bus) =>
      throw new UnsupportedNetwork(s"$component '$id' references unknown bus '$bus' via $port")
    }

  /** A carrier's value for the attribute a global constraint charges.
    *
    * Zero when the carrier is unknown or the column absent, which is the right
    * reading: a carrier with no declared intensity contributes nothing to the cap.
    */
  private def carrierAttribute(network: Network, carrier: String, attribute: String): Double =
    network
      .table("Carrier")
      .filter(t => t.has(carrier) && (t.spec.attribute(attribute).isDefined || t.static.contains(attribute)))
      .map(_.float(attribute, carrier))
      .filter(_.isFinite)
      .getOrElse(0.0)



/** A solved dispatch, addressable by component name. */
final case class LopfResult(
    network: Network,
    model: Lopf.Model,
    solution: LpSolution,
    /** Entities the network switched off, which have no variable in the model.
      *
      * PyPSA keeps an inactive component's column in its result frames carrying
      * 0.0, so the accessors below do the same rather than throwing. The
      * distinction the accessors exist to preserve is kept: a genuinely unknown
      * name still throws, because that means the caller and the model disagree
      * about what the network contains.
      */
    inactive: Map[String, IndexedSeq[String]] = Map.empty,
):
  private def isInactive(component: String, entity: String): Boolean =
    inactive.get(component).exists(_.contains(entity))
  def status: SolveStatus = solution.status

  /** The multiplier on one ramp constraint, in currency per MW.
    *
    * `mu_ramp_limit_up` and `mu_ramp_limit_down` upstream, and '''not''' divided by the
    * snapshot weighting the way [[marginalPrice]] is. That asymmetry is PyPSA's:
    * `post_processing` divides `buses_t.marginal_price` by the objective weighting and leaves
    * every `mu_*` alone, so a ramp multiplier is already in the units its row was written in.
    *
    * It exists because a ramped generator's reduced cost is not `marginal_cost - price`. Its
    * dispatch appears in its own ramp rows at `t` and in the next snapshot's at `t + 1`, so an
    * interior unit does NOT pin its bus price to its marginal cost -- and without these the
    * difference is unaccountable rather than merely unexplained. `LopfSuite` checks the
    * identity they complete.
    *
    * Zero where the row does not exist, which is every component with no ramp limit and every
    * snapshot past the last. A missing row contributes no term to the reduced cost, so zero is
    * the value that makes the identity read the same with and without it -- and an entity the
    * model has never heard of still throws, because that means the caller and the model
    * disagree about what the network contains.
    */
  def rampPrice(component: String, entity: String, snapshot: Int, side: Ramps.Side): Double =
    if !network.table(component).exists(_.ids.contains(entity)) then
      throw new NoSuchElementException(s"no $component '$entity' in this network")
    else
      model.map.rampRows
        .get((component, entity, snapshot, side))
        .map(row => model.translation.originalDuals(solution.dual)(row))
        .getOrElse(0.0)

  /** Total cost, which for a dispatch problem is the objective. */
  def objective: Double = solution.objectiveValue

  /** Dispatch of one entity at one snapshot.
    *
    * For a `StorageUnit` this is the net injection `p_dispatch − p_store`, which
    * is what PyPSA's `storage_units_t.p` holds — the unit has no single dispatch
    * variable, and returning either half alone would report a charging unit as
    * idle.
    */
  def dispatch(component: String, entity: String, snapshot: Int): Double =
    if isInactive(component, entity) then 0.0
    else if component == "StorageUnit" then
      storage(Storage.Dispatch, entity, snapshot) - storage(Storage.Store, entity, snapshot)
    else if component == "Store" then storage(Stores.Power, entity, snapshot)
    else solution.primal(model.map.column(component, entity, snapshot))

  /** Whether a committable generator is on, PyPSA's `status`. `true` for one that is not
    * committable, which has no status and is always available.
    */
  def committed(generator: String, snapshot: Int): Boolean =
    model.map.columns.get((Committables.statusKey("Generator"), generator, snapshot))
      .forall(solution.primal(_) > 0.5)

  /** A committable generator's start-up at a snapshot, PyPSA's `start_up`: 1 where it starts.
    * 0 for a generator that is not committable.
    */
  def startUp(generator: String, snapshot: Int): Double =
    model.map.columns.get((Committables.startUpKey("Generator"), generator, snapshot))
      .fold(0.0)(solution.primal(_))

  /** A committable generator's shut-down at a snapshot, PyPSA's `shut_down`. */
  def shutDown(generator: String, snapshot: Int): Double =
    model.map.columns.get((Committables.shutDownKey("Generator"), generator, snapshot))
      .fold(0.0)(solution.primal(_))

  /** A maintainable generator's or link's outage status, PyPSA's `maintenance`: 1 while an
    * outage covers the snapshot. 0 for an asset that is not maintainable.
    */
  def inMaintenance(component: String, entity: String, snapshot: Int): Double =
    model.map.columns.get((Maintenance.statusKey(component), entity, snapshot))
      .fold(0.0)(solution.primal(_))

  /** An optimised phase shifter's tap angle in degrees, the value of PyPSA's
    * `Transformer-phase_shift` variable. Only a transformer with `phase_shift_min <
    * phase_shift_max` has one; for any other this throws, since its shift is the given
    * `phase_shift` rather than a result.
    */
  def phaseShift(transformer: String, snapshot: Int): Double =
    solution.primal(model.map.column(PhaseShift.Variable, transformer, snapshot))

  /** A store's energy level at the '''end''' of a snapshot.
    *
    * PyPSA's `stores_t.e`, and the convention the balance is written in: what
    * remains after that snapshot's charging and discharging.
    */
  def energy(entity: String, snapshot: Int): Double = storage(Stores.Energy, entity, snapshot)

  /** A storage unit's state of charge at the '''end''' of a snapshot.
    *
    * PyPSA's convention, and the one the energy balance is written in: the value
    * recorded against snapshot `t` is what remains after that snapshot's
    * charging and discharging, not what was there before it.
    */
  def stateOfCharge(entity: String, snapshot: Int): Double =
    storage(Storage.SoC, entity, snapshot)

  def charging(entity: String, snapshot: Int): Double   = storage(Storage.Store, entity, snapshot)
  def discharging(entity: String, snapshot: Int): Double = storage(Storage.Dispatch, entity, snapshot)
  def spill(entity: String, snapshot: Int): Double      = storage(Storage.Spill, entity, snapshot)

  /** The chosen capacity of an entity — PyPSA's `<attr>_opt`.
    *
    * The given `p_nom`/`s_nom` for anything not extendable, so a caller can read
    * it uniformly without first asking which components were expanded. That is
    * the same convention PyPSA writes into `p_nom_opt`.
    */
  def capacity(component: String, entity: String): Double =
    val table = network.require(component)
    if !Expansion.isExtendable(table, entity) then
      table.float(Expansion.nominalAttribute(component), entity)
    else
      solution.primal(
        model.map.column(Expansion.capacityKey(component), entity, Expansion.NoSnapshot)
      )

  /** Total system cost: the objective plus the capital cost already sunk.
    *
    * PyPSA's objective is the cost of the *change* — it charges capital cost on
    * the whole optimal capacity and subtracts what the network came with — so on
    * `ac-dc-meshed` it reads −3,474,256 against a system cost of 18,441,021.
    */
  def totalSystemCost: Double = objective + Expansion.objectiveConstant(network)

  private def storage(variable: String, entity: String, snapshot: Int): Double =
    solution.primal(model.map.column(variable, entity, snapshot))

  /** Marginal price at a bus: the dual of its balance constraint.
    *
    * This is why the dual side of the solver was built carefully. A nodal price
    * is not a diagnostic here — it is a headline output of the model, and the
    * one an operator acts on.
    */
  def marginalPrice(bus: String, snapshot: Int): Double =
    val row = model.map.balanceRows.getOrElse(
      (bus, snapshot),
      throw new NoSuchElementException(s"no balance row for bus '$bus' at snapshot $snapshot"),
    )
    // Recovered through the row translation, so the sign convention matches the
    // constraint as it was written rather than as the solver reordered it.
    //
    // Divided by the same weight the costs were multiplied by, period factor
    // included -- PyPSA divides its own prices by `snapshot_weightings.objective`
    // multiplied by the period weighting at level 0. Dividing by only the
    // snapshot half would leave every price in a discounted period scaled by the
    // discount factor, which looks like a plausible price.
    model.translation.originalDuals(solution.dual)(row) / Periods.objectiveWeight(network, snapshot)
