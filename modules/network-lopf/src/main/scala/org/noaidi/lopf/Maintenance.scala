package org.noaidi.lopf

import org.noaidi.network.*

/** Maintenance scheduling on a fixed-capacity generator, as PyPSA 1.4.0 builds it (#179).
  *
  * A `maintainable` unit has to spend `maintenance_events` outages of `maintenance_duration`
  * hours each somewhere in the horizon, and loses `maintenance_pu` of its capacity while out.
  * Where is a decision. Per unit and snapshot there is a binary start `s(t)` and a status
  * `m(t)` in `[0, 1]` (`define_maintenance_variables`, `define_maintenance_start_variables`),
  * and `define_maintenance_constraints` ties them together:
  *
  * {{{
  * Σ_t s(t)                         =  maintenance_events
  * m(t) - Σ_{t' covering t} s(t')   =  0
  * s(t')                            =  0     where a window from t' runs past the horizon
  * }}}
  *
  * A window starting at `t'` is the shortest run of snapshots whose `generators` weightings
  * reach the duration, which [[windowEnds]] computes the way upstream does: `searchsorted` on
  * the cumulative weighting, against `duration · (1 − 1e-6)` past the window's start. Two
  * windows that overlap put `m` above 1, its bound, so the events are disjoint without a row
  * saying so.
  *
  * The status reaches the dispatch through the rows that bound it, which is where
  * `UnitCommitment` puts it. With `α = maintenance_pu`:
  *
  * {{{
  * fixed       lo · (1 - α·m)  <=  p  <=  hi · (1 - α·m)
  * committable lo · (u - α·w)  <=  p  <=  hi · (u - α·w),    w = u · m
  * }}}
  *
  * where `w` is the McCormick product `w <= u`, `w <= m`, `w >= u + m − 1`, `w >= 0`
  * (`define_operational_constraints_for_committables`). That decoupling is what lets a unit stay
  * committed through an outage at zero output, and so skip a start-up it would otherwise pay.
  *
  * Only fixed capacity: PyPSA's extendable case is a different linearisation
  * (`maintenance_capacity`), refused in both models. `UnitCommitment` builds it for its
  * generators; `Lopf` for fixed-capacity generators and links, as a mixed-integer problem
  * solved by branch-and-bound, with [[statusKey]] and [[startKey]] naming its columns.
  */
object Maintenance:

  /** The suffix of a start column's component key, which marks it as an integer column. */
  val StartSuffix: String = "-maintenance_start"

  /** The variable-map key of a component's outage status, after PyPSA's `{c}-maintenance`. */
  def statusKey(component: String): String = s"$component-maintenance"

  /** The variable-map key of a component's outage start, after `{c}-maintenance_start`. */
  def startKey(component: String): String = s"$component$StartSuffix"

  /** One maintainable unit's parameters. */
  final case class Outage(id: String, duration: Double, events: Int, fraction: Double)

  /** The maintainable generators of a table, in table order. */
  def units(table: ComponentTable): IndexedSeq[Outage] =
    if !(table.spec.attribute("maintainable").isDefined && table.static.contains("maintainable")) then
      IndexedSeq.empty
    else
      table.ids.filter(table.bool("maintainable", _)).map { id =>
        Outage(id, table.float("maintenance_duration", id), table.int("maintenance_events", id),
             table.float("maintenance_pu", id))
      }

  /** What `consistency_check` raises on in strict mode, which `optimize` asks for. PyPSA does
    * not solve these, so neither does this.
    */
  def reject(network: Network, table: ComponentTable, refuse: String => Nothing): Unit =
    val horizon = network.snapshots.indices.map(network.weighting("generators", _)).sum
    units(table).foreach { u =>
      // `<= 0` upstream, which a NaN passes; a NaN duration has no window at all, so it is
      // refused here as well rather than left to build one.
      if !(u.duration > 0.0) then
        refuse(s"generator '${u.id}' is maintainable with maintenance_duration = ${u.duration}; " +
          "PyPSA refuses a duration that is not positive")
      if u.events <= 0 then
        refuse(s"generator '${u.id}' is maintainable with maintenance_events = ${u.events}; " +
          "PyPSA refuses a count that is not positive")
      if u.duration * u.events > horizon then
        refuse(s"generator '${u.id}' needs ${u.events} maintenance event(s) of ${u.duration} h, " +
          s"more than the horizon's $horizon weighted hours; PyPSA refuses it as infeasible")
      if !u.fraction.isFinite then
        refuse(s"generator '${u.id}' has maintenance_pu = ${u.fraction}, which multiplies its " +
          "limits and has to be a finite number")
    }

  /** For each start `t'`, the last snapshot its window covers, or `weights.size` where the
    * window does not fit in the horizon. `searchsorted(cum, duration · (1 − 1e-6) + cum_prev)`,
    * left side: the first index whose cumulative weighting reaches the target.
    */
  def windowEnds(weights: IndexedSeq[Double], duration: Double): IndexedSeq[Int] =
    val cum = weights.scanLeft(0.0)(_ + _).tail
    weights.indices.map { start =>
      val target = duration * (1 - 1e-6) + (cum(start) - weights(start))
      val end    = cum.indexWhere(_ >= target)
      if end < 0 then weights.size else end
    }

  /** The starts whose window covers snapshot `t`: `[first t' with end(t') >= t, t]`. The ends
    * do not decrease, so that is every start at or before `t` still running at `t`.
    */
  def covering(ends: IndexedSeq[Int], t: Int): Range =
    val first = ends.indexWhere(_ >= t)
    if first < 0 || first > t then Range(0, 0) else first to t
