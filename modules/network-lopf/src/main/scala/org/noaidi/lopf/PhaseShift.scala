package org.noaidi.lopf

import org.noaidi.network.*

/** A phase-shifting transformer whose tap angle is a decision: `phase_shift_min < phase_shift_max`.
  *
  * PyPSA 1.3.0's `define_phase_shift_variables` gives each such transformer a per-snapshot
  * variable, in degrees, bounded by the two, with no cost. It takes the place of the constant
  * `phase_shift` in the two rows that read one:
  *
  * {{{
  * Kirchhoff     Σ_l C_lk x_l s_l + Σ_shifters C_lk · deg2rad · ps_l(t)  = 0
  * angle limit   -cap <= s + ps(t) · deg2rad / x_pu_eff <= cap
  * }}}
  *
  * which [[Lopf]] and [[AngleLimit]] build with [[Variable]] as the column's component key.
  * The variable moves only where it relieves a binding constraint, so on a network where
  * nothing binds the angle is a face and only the flows it leaves behind are a point.
  *
  * ==What PyPSA refuses==
  *
  * `optimize` runs `consistency_check(strict=[..., "phase_shift_bounds"])`, so two cases raise
  * rather than warn, and are refused here:
  *
  *   - a range with a bound that is not finite, which would leave the angle unbounded;
  *   - an inverted pair, `phase_shift_min > phase_shift_max`. The check's own message says the
  *     shift is then held at `phase_shift`, but under `strict` it raises first. This port used
  *     to hold the shift fixed there, which was an answer where PyPSA has none.
  *
  * A pair left equal, the default `0.0` and `0.0`, is no range and leaves `phase_shift` as the
  * constant. A NaN compares false either way, so it is neither a range nor inverted, as in
  * pandas.
  *
  * The `phase-shift-optimised` golden puts a shifter in parallel with a line whose rating
  * binds; PyPSA moves the tap to its bound and pays 26,680.29, against 34,160.27 at a fixed
  * zero shift. Until this was built the range was refused.
  */
object PhaseShift:

  /** The component key of the tap-angle column, after PyPSA's variable name. */
  val Variable: String = "Transformer-phase_shift"

  /** Each transformer whose shift is optimised, with its bounds in degrees. */
  def optimised(network: Network, refuse: String => Nothing): Map[String, (Double, Double)] =
    // Not `Branches.optional`, which maps every non-finite value to zero: used for a comparison
    // that rewrites an unbounded range to no range at all, where PyPSA sees `min < max` and
    // creates the variable.
    def bound(table: ComponentTable, attribute: String, id: String): Double =
      if table.spec.attribute(attribute).isEmpty && !table.static.contains(attribute) then 0.0
      else table.float(attribute, id)

    network.table("Transformer").toSeq.flatMap { table =>
      table.ids.flatMap { id =>
        val low  = bound(table, "phase_shift_min", id)
        val high = bound(table, "phase_shift_max", id)
        if low > high then
          refuse(
            s"Transformer '$id' has phase_shift_min = $low above phase_shift_max = $high; PyPSA's " +
              "strict consistency check raises on an inverted pair rather than solving"
          )
        if low < high then
          if !(low.isFinite && high.isFinite) then
            refuse(
              s"Transformer '$id' has an optimisable phase shift, phase_shift_min = $low and " +
                s"phase_shift_max = $high; PyPSA refuses a bound that is not finite, which would " +
                "leave the tap angle unbounded"
            )
          Some(id -> (low, high))
        else None
      }
    }.toMap
