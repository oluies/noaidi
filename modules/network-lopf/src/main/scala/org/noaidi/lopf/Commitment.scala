package org.noaidi.lopf

import org.noaidi.network.*

/** Commitment, which this model does not have and did not say so.
  *
  * A committable unit has a binary on/off status per snapshot. When off it
  * produces nothing; when on it must produce at least `p_min_pu · p_nom`, and it
  * pays `start_up_cost` and `shut_down_cost` for each transition and must
  * respect `min_up_time` and `min_down_time`. That is a mixed-integer model.
  * [[Lopf]] builds a linear one, and [[UnitCommitment]] builds the other.
  *
  * The separation was already the stated design — `Expansion`'s refusal of a
  * unit that is both committable '''and''' extendable said so in as many words.
  * What no code said is what happens to a unit that is merely committable, and
  * the answer was that [[Lopf]] solved it as though the flag were absent.
  *
  * ==Which is wrong in both directions==
  *
  * Worth stating, because the other findings in this port all erred one way.
  * Ignoring the status does not relax the problem, it '''replaces''' it:
  *
  *   - `p_min_pu` becomes a floor the unit can never leave, so a unit that
  *     should shut down is held at its minimum output at every snapshot. That
  *     makes the answer '''dearer''' than the truth, and on a network whose
  *     load falls below the sum of the minima it makes a feasible problem
  *     '''infeasible'''.
  *   - `start_up_cost`, `shut_down_cost`, `min_up_time` and `min_down_time` are
  *     dropped outright, which makes it '''cheaper'''.
  *
  * On the `unit-commitment` fixture the first effect dominates: solved as a
  * linear program it costs 18,500 against PyPSA's 17,000, with `mid` pinned at
  * its 30 MW minimum through four snapshots where the commitment solution has it
  * off. A number 9% high, reported `Optimal`.
  *
  * ==Every committable unit, not only the ones where it bites==
  *
  * A unit with `committable = True` and every commitment attribute left at its
  * default — no minimum output, no transition costs, no minimum times — really
  * does have the same optimum either way, and refusing it is a refusal this
  * model did not strictly need to make.
  *
  * It is refused anyway. Deciding that a commitment is vacuous means getting six
  * attributes right at once, several of them `static or series`, and being wrong
  * in the permissive direction returns a plausible number rather than an error —
  * which is the failure this whole line of work exists to stop. A spurious
  * refusal is loud, and the caller has two ways out: [[UnitCommitment]], or
  * clearing the flag they did not need. Being wrong quietly has none.
  */
object Commitment:

  /** Refuse the two flags that make availability an integer decision. */
  def reject(network: Network, refuse: String => Nothing): Unit =
    rejectCommittable(network, refuse)
    rejectMaintainable(network, refuse)

  /** Refuse the maintainable entities this model does not schedule.
    *
    * PyPSA 1.3.0 added maintenance scheduling: `maintenance_events` outages of
    * `maintenance_duration` hours each, placed by a binary start and taking `maintenance_pu`
    * of the capacity while they last. [[Lopf]] schedules it now on a fixed-capacity generator
    * or link, with [[Maintenance]]'s rows and Prima's branch-and-bound, as [[UnitCommitment]]
    * does for its generators. Two cases are still a different formulation and are refused:
    *
    *   - an extendable maintainable asset, which PyPSA linearises with a
    *     `maintenance_capacity` variable bounded by McCormick rows against `p_nom` itself;
    *   - a multi-period network, where a window that would cross an inactive snapshot is
    *     masked out of the starts and this model's windows are not.
    *
    * Swept over every table declaring the attribute, since PyPSA puts `maintainable` on
    * Generator, Link and Process; a Process is refused whole elsewhere.
    */
  private def rejectMaintainable(network: Network, refuse: String => Nothing): Unit =
    network.tables.values.foreach { table =>
      if table.spec.attribute("maintainable").isDefined && table.static.contains("maintainable")
      then
        table.ids.foreach { id =>
          if table.bool("maintainable", id) then
            if Expansion.isExtendable(table, id) then
              refuse(
                s"${table.spec.name} '$id' is maintainable and extendable; PyPSA scales its " +
                  "outage by the capacity variable through a McCormick linearisation, which this " +
                  "model does not build -- maintenance is scheduled on a fixed capacity only"
              )
            if network.isMultiPeriod then
              refuse(
                s"${table.spec.name} '$id' is maintainable on a multi-period network; PyPSA masks " +
                  "maintenance windows by activity across periods, which this model does not"
              )
        }
    }

  /** Refuse the committable entities this model does not commit.
    *
    * A committable generator is built, with [[Committables]]' rows and Prima's branch-and-bound:
    * unit commitment on a network, as PyPSA's `optimize` does it. What is still a different
    * formulation, and refused:
    *
    *   - a committable Link or Process, whose status scales a branch flow;
    *   - a committable generator that is also extendable, which PyPSA writes with a big-M
    *     against the capacity variable, or ramp-limited, whose start-up and shut-down ramps
    *     are rows against the status, or maintainable, where the outage meets the status
    *     through a McCormick product (built in [[UnitCommitment]], not here);
    *   - `stand_by_cost`, which charges the status and is not in this objective;
    *   - a multi-period network, where a unit outside its build years has no status.
    *
    * Swept over every table declaring the attribute, since PyPSA declares `committable` on
    * Link and Process as well as Generator.
    */
  private def rejectCommittable(network: Network, refuse: String => Nothing): Unit =
    network.tables.values.foreach { table =>
      if table.spec.attribute("committable").isDefined && table.static.contains("committable") then
        table.ids.foreach { id =>
          if table.bool("committable", id) then
            val what = s"${table.spec.name} '$id' is committable"
            if table.spec.name != "Generator" then
              refuse(s"$what; a committable ${table.spec.name} scales a branch flow by its status, " +
                "which this model does not build -- only committable generators are committed")
            if Expansion.isExtendable(table, id) then
              refuse(s"$what and extendable; PyPSA bounds it with a big-M against the capacity " +
                "variable, which this model does not build")
            if Ramps.limited(table, id, network.snapshots.indices) then
              refuse(s"$what and ramp-limited; PyPSA's start-up and shut-down ramps are rows " +
                "against the status, which this model does not build")
            if table.static.contains("maintainable") && table.bool("maintainable", id) then
              refuse(s"$what and maintainable; the outage meets the status through a McCormick " +
                "product, built in UnitCommitment and not in the LOPF")
            val standBy = ("statically", table.float("stand_by_cost", id)) +:
              network.snapshots.indices.map(t => (s"at snapshot $t", table.valueAt("stand_by_cost", id, t)))
            standBy.find((_, v) => v.isFinite && v != 0.0).foreach { (where, v) =>
              refuse(s"$what with stand_by_cost = $v $where; PyPSA charges it on the status, and " +
                "this objective does not")
            }
            if network.isMultiPeriod then
              refuse(s"$what on a multi-period network; commitment chains minimum up and down " +
                "times across a flat horizon, and a unit outside its build years has no status")
        }
    }
