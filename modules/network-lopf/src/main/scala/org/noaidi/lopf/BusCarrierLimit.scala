package org.noaidi.lopf

import io.github.oluies.prima.LpBuilder
import org.noaidi.network.*

/** Per-bus capacity limits by carrier: the `nom_min_<carrier>` and `nom_max_<carrier>` columns
  * of `buses.csv` (#187).
  *
  * PyPSA 1.4.0's `define_nominal_constraints_per_bus_carrier`, deprecated since 1.0 in favour
  * of a `tech_capacity_expansion_limit` global constraint and still applied. For each such
  * column and each bus with a value in it:
  *
  * {{{
  * Σ capacity of the extendable one-ports of that carrier at that bus   <=  nom_max_<carrier>
  *                                                                        >=  nom_min_<carrier>
  * }}}
  *
  * One-ports only, and in one row whatever their unit: a generator's and a storage unit's
  * `p_nom` and a store's `e_nom` sum together. A branch never counts, which is the difference
  * from [[TechCapacityLimit]]'s bus scope, where a branch counts at `bus0`.
  *
  * ==Which columns, and what PyPSA does with the rest==
  *
  * Every bus column starting `nom_` is read. One that is neither `nom_min_` nor `nom_max_`,
  * or whose remainder is not a carrier, is skipped with a warning upstream, and skipped here.
  * On a network with investment periods the remainder may also be `<carrier>_<period>`, which
  * limits the assets active in that period ([[Periods.activeIn]]); a period the horizon does
  * not declare is skipped too. Without one, the filter is the `active` flag alone, as in
  * `filter_by_active_assets(ext_i, None)`. A suffix that is not an integer, or a remainder
  * with no `_` to split, makes PyPSA raise, and is refused here.
  *
  * A bus whose sum has no term gets no row. linopy drops a row with an empty left-hand side,
  * so a `nom_min` of 30 at a bus with nothing extendable of that carrier is not the
  * infeasibility `0 >= 30` would be. The `bus-carrier-limits` golden has one such column.
  *
  * Until #187 this port refused the columns, and before that it ignored them.
  */
object BusCarrierLimit:

  private enum Sense:
    case AtMost, AtLeast

  /** The bus columns PyPSA turns into rows, each with its sense, carrier and period scope. */
  private final case class Spec(column: String, sense: Sense, carrier: String, scope: Option[String])

  private def specs(network: Network, buses: ComponentTable, refuse: String => Nothing): Seq[Spec] =
    val carriers = network.table("Carrier").map(_.ids.toSet).getOrElse(Set.empty)
    buses.static.keys.toSeq.sorted.flatMap { column =>
      val sense =
        if column.startsWith("nom_min_") then Some(Sense.AtLeast)
        else if column.startsWith("nom_max_") then Some(Sense.AtMost)
        else None
      sense.flatMap { s =>
        val remainder = column.drop("nom_max_".length)
        if carriers.contains(remainder) then Some(Spec(column, s, remainder, None))
        else if network.investmentPeriods.nonEmpty then
          // `carrier, period = remainder.rsplit("_", 1); period = int(period)`.
          val cut = remainder.lastIndexOf('_')
          if cut < 0 then
            refuse(s"Bus column '$column' names no carrier, and on a network with investment " +
              "periods PyPSA splits it as <carrier>_<period>, which raises without a '_'")
          val (carrier, suffix) = (remainder.take(cut), remainder.drop(cut + 1))
          val period = suffix.toIntOption.getOrElse(
            refuse(s"Bus column '$column' ends in '$suffix', which PyPSA reads as an investment " +
              "period with int() and raises on"))
          val declared = network.investmentPeriods.find(_.trim.toDoubleOption.contains(period.toDouble))
          if carriers.contains(carrier) then declared.map(p => Spec(column, s, carrier, Some(p)))
          else None
        else None
      }
    }

  /** A cell's limit, or `None` where it is blank: `rhs.notnull()` upstream. */
  private def value(buses: ComponentTable, column: String, bus: String, refuse: String => Nothing)
      : Option[Double] =
    val row = buses.ids.indexOf(bus)
    val v = buses.static(column) match
      case Column.Floats(values) => values(row)
      case Column.Ints(values)   => values(row).toDouble
      case Column.Strings(values) =>
        val text = values(row).trim
        if text.isEmpty || text.equalsIgnoreCase("nan") then Double.NaN
        else text.toDoubleOption.getOrElse(
          refuse(s"Bus '$bus' has $column = '$text', which is not a number of MW"))
      case Column.Bools(_) =>
        refuse(s"Bus column '$column' holds booleans, where PyPSA reads a capacity limit")
    Option.when(!v.isNaN)(v)

  /** The extendable one-ports of `carrier` at `bus`, active in `scope` where one is given. */
  private def terms(
      network: Network,
      columns: scala.collection.Map[(String, String, Int), Int],
      carrier: String,
      bus: String,
      scope: Option[String],
  ): Seq[(Int, Double)] =
    Expansion.nominalAttribute.keys.toIndexedSeq.sorted.flatMap { component =>
      network.table(component).toIndexedSeq.flatMap { table =>
        val onePort = Role.of(table.spec) == Role.Attached
        val carried = table.spec.attribute("carrier").isDefined || table.static.contains("carrier")
        if !onePort || !carried then IndexedSeq.empty
        else
          Expansion
            .extendables(table)
            .filter { id =>
              table.string("carrier", id) == carrier && table.string("bus", id) == bus &&
                scope.forall(Periods.activeIn(table, id, _))
            }
            .map(id => columns((Expansion.capacityKey(component), id, Expansion.NoSnapshot)) -> 1.0)
      }
    }

  /** Emit the rows. Every one is an inequality, so this belongs with the other limits laid
    * over a finished model, after the last equality.
    */
  def constrain(
      network: Network,
      columns: scala.collection.Map[(String, String, Int), Int],
      builder: LpBuilder,
      refuse: String => Nothing,
  ): Unit =
    network.table("Bus").foreach { buses =>
      specs(network, buses, refuse).foreach { spec =>
        buses.ids.foreach { bus =>
          value(buses, spec.column, bus, refuse).foreach { limit =>
            val row = terms(network, columns, spec.carrier, bus, spec.scope)
            // An infinite limit in its own direction bounds nothing. In the other it is a
            // capacity of minus infinity or above infinity, which PyPSA's LP cannot meet.
            val vacuous = spec.sense match
              case Sense.AtMost  => limit == Double.PositiveInfinity
              case Sense.AtLeast => limit == Double.NegativeInfinity
            if row.nonEmpty && !vacuous then
              if limit.isInfinite then
                refuse(s"Bus '$bus' has ${spec.column} = $limit, which no capacity can meet")
              spec.sense match
                case Sense.AtMost  => builder.lessThan(row, limit)
                case Sense.AtLeast => builder.greaterThan(row, limit)
          }
        }
      }
    }
