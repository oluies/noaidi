package org.noaidi.lopf

import org.noaidi.network.*

/** Attributes PyPSA 1.4.0's optimiser reads and this port did not: refused by name.
  *
  * Each was silently dropped, so a network setting one was solved as if it had not, and the
  * answer came back `Optimal` and different from PyPSA's. A code review of #174 and #175
  * found them, each with a worked example (#178, #182, #183, #187). Refusing is the smallest
  * change that ends the silent mis-solve. Building any of them is a feature with its own
  * golden, and deletes its case here, the way `GapRefusalSuite` asks a closed gap to.
  *
  * Each check fires only where PyPSA's own reading would change the answer, so a value that
  * PyPSA ignores, or a default, still solves: refusing more than that is the over-refusal
  * `max_relative_growth` taught.
  */
object Ignored:

  /** The one-port components whose `sign` PyPSA multiplies into the bus balance. */
  private val signed = Seq("Generator", "Load", "StorageUnit", "Store")

  def reject(network: Network, refuse: String => Nothing): Unit =
    rejectSign(network, refuse)
    rejectNominalSet(network, refuse)
    rejectAngleLimit(network, refuse)
    rejectBusCarrierLimits(network, refuse)

  /** `sign` scales a one-port's term in the bus balance, and a load's `p_set` on the right-hand
    * side (`constraints.py`, `define_nodal_balance_constraints`). The balance here writes the
    * defaults in: +1 for a generator, storage unit or store, and -1 for a load.
    */
  def rejectSign(network: Network, refuse: String => Nothing): Unit =
    signed.flatMap(network.table).foreach { table =>
      if table.static.contains("sign") then
        val default = ComponentTable.empty(table.spec).float("sign", "")
        table.ids.foreach { id =>
          val sign = table.float("sign", id)
          if sign != default then
            refuse(
              s"${table.spec.name} '$id' has sign = $sign; PyPSA multiplies its term in the bus " +
                s"balance by it, and this model writes the default, $default, in its place"
            )
        }
    }

  /** `define_fixed_nominal_constraints` pins an extendable asset's capacity to a finite
    * `{p,s,e}_nom_set`. Only the extendable ones: the constraint selects the capacity
    * variable, which a fixed asset does not have.
    */
  def rejectNominalSet(network: Network, refuse: String => Nothing): Unit =
    Expansion.nominalAttribute.foreach { (component, attribute) =>
      network.table(component).foreach { table =>
        val set = s"${attribute}_set"
        if table.static.contains(set) then
          Expansion.extendables(table).foreach { id =>
            val value = table.float(set, id)
            if value.isFinite then
              refuse(
                s"$component '$id' is extendable with $set = $value; PyPSA fixes its capacity " +
                  s"there, and this model would choose $attribute freely between " +
                  s"${attribute}_min and ${attribute}_max"
              )
          }
      }
    }

  /** `define_voltage_angle_constraints` caps the angle difference across an AC line or a
    * transformer at a finite `v_ang_max`, which bounds its flow. `v_ang_min` is deprecated
    * and ignored upstream, so it is not refused.
    */
  def rejectAngleLimit(network: Network, refuse: String => Nothing): Unit =
    Seq("Line", "Transformer").flatMap(network.table).foreach { table =>
      if table.static.contains("v_ang_max") then
        table.ids.foreach { id =>
          val limit = table.float("v_ang_max", id)
          val ac    = table.spec.name == "Transformer" || table.string("carrier", id) == "AC"
          if ac && limit.isFinite then
            refuse(
              s"${table.spec.name} '$id' has v_ang_max = $limit degrees; PyPSA caps its voltage " +
                "angle difference there, which bounds its flow, and this model has no angle rows"
            )
        }
    }

  /** `define_nominal_constraints_per_bus_carrier` reads every `Bus` column named
    * `nom_min_<carrier>` or `nom_max_<carrier>` (with an optional `_<period>`). Deprecated
    * upstream since 1.0, and still applied in 1.4.0.
    */
  def rejectBusCarrierLimits(network: Network, refuse: String => Nothing): Unit =
    network.table("Bus").foreach { buses =>
      buses.static.foreach { (column, values) =>
        if column.startsWith("nom_min_") || column.startsWith("nom_max_") then
          // A custom column, so `CsvReader` infers its type from the cells: whole numbers,
          // floats, or text when a cell will not parse. A set limit is a finite number in each.
          val set: Int => Boolean = values match
            case Column.Ints(_)    => _ => true
            case Column.Floats(v)  => i => v(i).isFinite
            case Column.Strings(v) => i => v(i).trim.toDoubleOption.exists(_.isFinite)
            case Column.Bools(_)   => _ => false
          buses.ids.indices.find(set).foreach { i =>
            refuse(
              s"Bus '${buses.ids(i)}' sets $column, a per-bus capacity limit PyPSA still " +
                "applies (deprecated since 1.0); express it as a tech_capacity_expansion_limit " +
                "global constraint, which this model builds"
            )
          }
      }
    }
