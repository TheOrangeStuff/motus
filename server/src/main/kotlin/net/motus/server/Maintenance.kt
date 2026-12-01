package net.motus.server

import net.motus.shared.MaintenanceItem
import kotlin.math.max

object Maintenance {
    private const val MI = 1.609344
    private const val DAY = 86_400_000L

    /** A sensible starting schedule (owner's manual intervals vary; every item is editable). Names match the app's service kinds. */
    val suggested: List<MaintenanceItem> = listOf(
        MaintenanceItem(name = "Oil change", intervalKm = 5_000 * MI, intervalDays = 182),
        MaintenanceItem(name = "Tire pressure check", intervalDays = 30),
        MaintenanceItem(name = "Tire rotation", intervalKm = 6_000 * MI, intervalDays = 182),
        MaintenanceItem(name = "Air filter", intervalKm = 15_000 * MI, intervalDays = 365),
        MaintenanceItem(name = "Cabin air filter", intervalKm = 15_000 * MI, intervalDays = 365),
        MaintenanceItem(name = "Brakes", intervalKm = 12_000 * MI, intervalDays = 365, notes = "Inspect pads, rotors and fluid"),
        MaintenanceItem(name = "Battery", intervalDays = 365, notes = "Load test; Mōtus watches resting and cranking voltage too"),
        MaintenanceItem(name = "Wiper blades", intervalDays = 365),
        MaintenanceItem(name = "Coolant", intervalKm = 50_000 * MI, intervalDays = 5 * 365),
        MaintenanceItem(name = "Transmission fluid", intervalKm = 60_000 * MI),
        MaintenanceItem(name = "Spark plugs", intervalKm = 100_000 * MI),
    )

    /**
     * Due when either interval has run out; "soon" within 10% of the interval
     * (at least 300 mi / 7 days); "unknown" when it has never been recorded as done.
     */
    fun status(m: MaintenanceItem, odoNow: Double?, now: Long): MaintenanceItem {
        if (m.lastAt == null && m.lastKm == null) return m.copy(status = "unknown")
        val dueKm = if (m.intervalKm != null && m.lastKm != null) m.lastKm!! + m.intervalKm!! else null
        val dueAt = if (m.intervalDays != null && m.lastAt != null) m.lastAt!! + m.intervalDays!! * DAY else null
        val remKm = if (dueKm != null && odoNow != null) dueKm - odoNow else null
        val remDays = dueAt?.let { (it - now).toDouble() / DAY }
        val due = (remKm != null && remKm <= 0) || (remDays != null && remDays <= 0)
        val soon = (remKm != null && remKm <= max(300 * MI, m.intervalKm!! * 0.1)) ||
            (remDays != null && remDays <= max(7.0, m.intervalDays!! * 0.1))
        return m.copy(status = if (due) "due" else if (soon) "soon" else "ok", dueKm = dueKm, dueAt = dueAt, remainingKm = remKm, remainingDays = remDays)
    }
}
