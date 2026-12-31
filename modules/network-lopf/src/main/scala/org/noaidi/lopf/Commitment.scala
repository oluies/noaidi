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

  /** Refuse any committable entity.
    *
    * Swept over every table declaring the attribute rather than over `Generator`
    * by name: PyPSA declares `committable` on Link and Process too, and a third
    * literal copy of the component list is one more place to miss when a class is
    * added.
    */
  private def rejectCommittable(network: Network, refuse: String => Nothing): Unit =
    network.tables.values.foreach { table =>
      if table.spec.attribute("committable").isDefined && table.static.contains("committable") then
        table.ids.foreach { id =>
          if table.bool("committable", id) then
            // The remedy is qualified rather than a bare "use UnitCommitment".
            // That model is formulated without branch flows, so it refuses any
            // network carrying a branch, storage or a global constraint -- which
            // is most of them, and every network that can hold a committable
            // Link at all. Naming it without that caveat sends the reader to a
            // path that refuses them a second time for an unrelated reason.
            refuse(
              s"${table.spec.name} '$id' is committable, which is a binary status per snapshot and " +
                "so a mixed-integer model; this builds a linear one, and solving it with the flag " +
                "ignored holds the unit at its p_min_pu floor when it should be off. Clear the flag " +
                "if the commitment is not wanted, or use UnitCommitment -- which models a single " +
                "bus and so takes no network with branches"
            )
        }
    }
