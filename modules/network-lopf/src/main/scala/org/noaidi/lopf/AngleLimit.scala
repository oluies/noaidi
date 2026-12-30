package org.noaidi.lopf

import io.github.oluies.prima.LpBuilder
import org.noaidi.network.*
import org.noaidi.pf.Branches

/** A voltage-angle limit on an AC line or a transformer, `v_ang_max`, as flow bounds (#183).
  *
  * New in PyPSA 1.4.0: `define_voltage_angle_constraints` caps the linearised angle difference
  * across a branch at a finite `v_ang_max`, in degrees. That difference is `x_pu_eff * s` on a
  * line and `x_pu_eff * s + phase_shift` on a transformer, so dividing through by the
  * strictly positive `x_pu_eff` turns the cap into two rows on the branch's flow column:
  *
  * {{{
  * line          -cap <= s <= cap                     cap    = deg2rad(v_ang_max)   / x_pu_eff
  * transformer   -cap - offset <= s <= cap - offset   offset = deg2rad(phase_shift) / x_pu_eff
  * }}}
  *
  * Rows rather than tightened column bounds, as PyPSA writes them, so they sit beside the
  * thermal limit -- a fixed rating in the column, or an extendable one in its capacity rows --
  * without either having to know about the other.
  *
  * What PyPSA selects, and so what this does: lines whose carrier is AC and every transformer,
  * with a finite `v_ang_max`, at the snapshots they are active. `v_ang_min` is deprecated
  * upstream and ignored, since `v_ang_max` applies symmetrically. An optimisable phase shift
  * ([[PhaseShift]]) enters a transformer's rows as a column, `s + ps · deg2rad / x` within
  * `[-cap, cap]`, where a fixed one enters as the offset.
  *
  * `x_pu_eff` is `Cycles.impedance`'s AC reading, the one the Kirchhoff rows use: `x / v_nom^2`
  * on a line, `x * tap_ratio / s_nom` on a transformer.
  */
object AngleLimit:

  def constrain(
      network: Network,
      snapshots: Range,
      column: (String, String, Int) => Int,
      builder: LpBuilder,
      optimisedShift: String => Boolean = _ => false,
  ): Unit =
    Seq("Line", "Transformer").flatMap(network.table).foreach { table =>
      val component = table.spec.name
      if table.static.contains("v_ang_max") then
        table.ids.foreach { id =>
          val limit = table.float("v_ang_max", id)
          val ac    = component == "Transformer" || table.string("carrier", id) == "AC"
          if ac && limit.isFinite then
            val x   = Cycles.impedance(network, component, id, "AC")
            val cap = math.toRadians(limit) / x
            // PyPSA masks a cap that is not finite -- a zero reactance -- rather than emitting a
            // row with an infinite right-hand side, and so does this.
            snapshots.foreach { t =>
              if cap.isFinite && Periods.activeAt(network, table, id, t) then
                // A shifter whose tap is a decision carries it into the row as a column,
                // `s + ps · deg2rad / x` within `[-cap, cap]`; a fixed one as the offset.
                if component == "Transformer" && optimisedShift(id) then
                  val row = Seq(column(component, id, t) -> 1.0,
                                column(PhaseShift.Variable, id, t) -> math.toRadians(1.0) / x)
                  builder.greaterThan(row, -cap)
                  builder.lessThan(row, cap)
                else
                  val offset =
                    if component == "Transformer" then
                      math.toRadians(Branches.optionalAt(table, "phase_shift", id, t)) / x
                    else 0.0
                  val flow = Seq(column(component, id, t) -> 1.0)
                  builder.greaterThan(flow, -cap - offset)
                  builder.lessThan(flow, cap - offset)
            }
        }
    }
