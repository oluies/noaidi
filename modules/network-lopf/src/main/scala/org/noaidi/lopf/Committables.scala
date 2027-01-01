package org.noaidi.lopf

import io.github.oluies.prima.LpBuilder
import org.noaidi.network.*

/** Committable generators inside the LOPF: unit commitment on a network.
  *
  * PyPSA's unit commitment is `optimize` itself, with `committable = True` on some generators:
  * the status, start-up and shut-down variables sit beside the power flow, and the problem is
  * mixed-integer. [[UnitCommitment]] builds the same rows over a single bus, without branch
  * flows, and has matched PyPSA there since before this existed. This is those rows for
  * [[Lopf]], so a committable unit can sit on a network, and its answer is checked against
  * the `network-commitment` golden.
  *
  * Per committable generator `g` and snapshot `t`, with `lo = p_nom · p_min_pu(t)` and
  * `hi = p_nom · p_max_pu(t)`:
  *
  * {{{
  * lo · u(t)  <=  p(t)  <=  hi · u(t)                 define_operational_constraints_for_committables
  * su(t) - sd(t) = u(t) - u(t-1)                       the transition, u(-1) from the history
  * u(t) = prior status               for t < the residual of min_up_time or min_down_time
  * Σ su over the last min_up_time   <= u(t)
  * Σ sd over the last min_down_time <= 1 - u(t)
  * }}}
  *
  * `u` is binary; `su` and `sd` follow from it. Start-up and shut-down costs enter the
  * objective per snapshot and '''unweighted''', `var * cost` in `define_objective`, not
  * multiplied by the snapshot weighting the marginal cost carries.
  *
  * The transition is one equality where PyPSA writes two inequalities, `su >= u - u_prev` and
  * `sd >= u_prev - u`. With non-negative costs the optimum is the same, and it is the form
  * [[UnitCommitment]] was checked in. The pre-horizon history, `up_time_before` and
  * `down_time_before`, reads as PyPSA's `_status_history` does; see [[Unit]].
  */
object Committables:

  /** The variable-map key suffixes, after PyPSA's variable names. */
  val StatusSuffix: String   = "-status"
  val StartUpSuffix: String  = "-start_up"
  val ShutDownSuffix: String = "-shut_down"

  def statusKey(component: String): String   = s"$component$StatusSuffix"
  def startUpKey(component: String): String  = s"$component$StartUpSuffix"
  def shutDownKey(component: String): String = s"$component$ShutDownSuffix"

  /** One committable unit's commitment parameters. */
  final case class Unit(id: String, minUp: Int, minDown: Int, upTimeBefore: Int, downTimeBefore: Int):
    /** Whether the unit was on in the snapshot before the horizon: `down_time_before > 0` wins,
      * and with both counters at zero it has been off indefinitely (#180).
      */
    def initiallyUp: Boolean = downTimeBefore == 0 && upTimeBefore > 0

    /** The head of the horizon whose status the history already fixes: the residual of the
      * minimum up or down time the unit was serving when the horizon began.
      */
    def forcedPrefix: Int =
      if downTimeBefore > 0 then math.max(minDown - downTimeBefore, 0)
      else if upTimeBefore > 0 then math.max(minUp - upTimeBefore, 0)
      else 0

    def forcedValue: Double = if initiallyUp then 1.0 else 0.0

  /** Whether a generator is committable. */
  def isCommittable(table: ComponentTable, id: String): Boolean =
    table.spec.attribute("committable").isDefined && table.static.contains("committable") &&
      table.bool("committable", id)

  /** The committable units of a generator table, in table order. */
  def units(table: ComponentTable): IndexedSeq[Unit] =
    table.ids.filter(isCommittable(table, _)).map { id =>
      Unit(id, table.int("min_up_time", id), table.int("min_down_time", id),
           table.int("up_time_before", id), table.int("down_time_before", id))
    }

  /** Declare a unit's status, start-up and shut-down columns at snapshot `t`. */
  def declareColumns(
      table: ComponentTable,
      unit: Unit,
      t: Int,
      declare: (String, String, Int, Double, Double, Double) => scala.Unit,
  ): scala.Unit =
    val component = table.spec.name
    declare(statusKey(component), unit.id, t, 0.0, 1.0, 0.0)
    declare(startUpKey(component), unit.id, t, 0.0, 1.0, table.valueAt("start_up_cost", unit.id, t))
    declare(shutDownKey(component), unit.id, t, 0.0, 1.0, table.valueAt("shut_down_cost", unit.id, t))

  /** The equalities: each snapshot's transition, and the head the history fixes. */
  def transitions(
      component: String,
      unit: Unit,
      snapshots: Range,
      column: (String, String, Int) => Int,
      builder: LpBuilder,
  ): scala.Unit =
    snapshots.foreach { t =>
      val on = column(statusKey(component), unit.id, t)
      val su = column(startUpKey(component), unit.id, t)
      val sd = column(shutDownKey(component), unit.id, t)
      if t == snapshots.head then
        builder.equalityConstraint(Seq(su -> 1.0, sd -> -1.0, on -> -1.0), -unit.forcedValue)
      else
        val before = column(statusKey(component), unit.id, t - 1)
        builder.equalityConstraint(Seq(su -> 1.0, sd -> -1.0, on -> -1.0, before -> 1.0), 0.0)
      if t - snapshots.head < unit.forcedPrefix then
        builder.equalityConstraint(Seq(on -> 1.0), unit.forcedValue)
    }

  /** The inequalities: the limits scaled by the status, and the minimum up and down times. */
  def limits(
      component: String,
      unit: Unit,
      snapshots: Range,
      column: (String, String, Int) => Int,
      bounds: Int => (Double, Double),
      builder: LpBuilder,
  ): scala.Unit =
    snapshots.foreach { t =>
      val p        = column(component, unit.id, t)
      val on       = column(statusKey(component), unit.id, t)
      val (lo, hi) = bounds(t)
      builder.lessThan(Seq(p -> 1.0, on -> -hi), 0.0)
      builder.greaterThan(Seq(p -> 1.0, on -> -lo), 0.0)
      if unit.minUp > 1 then
        val window = (math.max(snapshots.head, t - unit.minUp + 1) to t)
          .map(i => column(startUpKey(component), unit.id, i) -> 1.0)
        builder.lessThan(window :+ (on -> -1.0), 0.0)
      if unit.minDown > 1 then
        val window = (math.max(snapshots.head, t - unit.minDown + 1) to t)
          .map(i => column(shutDownKey(component), unit.id, i) -> 1.0)
        builder.lessThan(window :+ (on -> 1.0), 1.0)
    }
