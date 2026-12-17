package com.pulsarnav.app.maintenance

import kotlin.math.roundToInt

enum class FuelSortOrder(val key: String, val label: String, val shortLabel: String) {
    DATE_DESC("date_desc", "Date (Newest first)", "Date ↓"),
    DATE_ASC("date_asc", "Date (Oldest first)", "Date ↑"),
    ODO_DESC("odo_desc", "Odometer (High → Low)", "Odo ↓"),
    COST_DESC("cost_desc", "Amount (High → Low)", "Cost ↓"),
    MILEAGE_DESC("mileage_desc", "Mileage (Best first)", "km/l ↓");

    companion object {
        fun fromKey(key: String?): FuelSortOrder =
            entries.firstOrNull { it.key == key } ?: DATE_DESC
    }
}

enum class FuelPromptType {
    NONE,
    NEEDS_INITIAL_SETUP,
    LOW_RESERVE,
    SYNC_STALE_OR_PARTIAL
}

data class FuelTankStateResult(
    val newLiters: Float,
    val newPercent: Int,
    val newDteKm: Int
)

data class FuelPromptDecision(
    val type: FuelPromptType,
    val title: String,
    val message: String,
    val ctaLabel: String
)

/**
 * Pure-Kotlin fuel economy, reserve-to-reserve, partial-fill estimate, DTE decay,
 * and rider fuel-sync prompt engine.
 */
object FuelEconomyCalculator {

    private const val MIN_VALID_KMPL = 5.0
    private const val MAX_VALID_KMPL = 120.0
    const val DEFAULT_FALLBACK_KMPL = 35.0
    const val PROMPT_DISTANCE_THRESHOLD_KM = 180.0
    const val PROMPT_STALE_SYNC_MS = 7L * 24 * 60 * 60 * 1000

    fun sortEntries(entries: List<FuelEntry>, sortOrder: FuelSortOrder): List<FuelEntry> {
        if (entries.size <= 1) return entries.toList()
        return when (sortOrder) {
            FuelSortOrder.DATE_DESC -> entries.sortedWith(
                compareByDescending<FuelEntry> { it.timestampMs }.thenByDescending { it.odometerKm }
            )
            FuelSortOrder.DATE_ASC -> entries.sortedWith(
                compareBy<FuelEntry> { it.timestampMs }.thenBy { it.odometerKm }
            )
            FuelSortOrder.ODO_DESC -> entries.sortedWith(
                compareByDescending<FuelEntry> { it.odometerKm }.thenByDescending { it.timestampMs }
            )
            FuelSortOrder.COST_DESC -> entries.sortedWith(
                compareByDescending<FuelEntry> { it.totalCostInr }.thenByDescending { it.timestampMs }
            )
            FuelSortOrder.MILEAGE_DESC -> entries.sortedWith(
                compareByDescending<FuelEntry> { it.calculatedKmpl ?: -1.0 }
                    .thenByDescending { it.timestampMs }
            )
        }
    }

    /**
     * Sorts entries newest-first while computing exact segment mileage across:
     * - Full-Tank cycles (`FULL_TANK -> ... -> FULL_TANK`, summing intermediate liters up to closing fill)
     * - Reserve-to-Reserve cycles (`FROM_RESERVE -> ... -> FROM_RESERVE`, summing fuel added at opening reserve
     *   and intermediate fills up to right before arriving back at reserve)
     */
    fun recalculateChainedStats(list: List<FuelEntry>): List<FuelEntry> {
        if (list.isEmpty()) return emptyList()

        val sortedAsc = list.sortedWith(compareBy<FuelEntry>({ it.timestampMs }, { it.odometerKm }))
        val computedAsc = ArrayList<FuelEntry>(sortedAsc.size)

        var lastFullOdo: Double? = null
        var litersSinceFull = 0.0

        var lastReserveOdo: Double? = null
        var litersSinceReserve = 0.0

        for (entry in sortedAsc) {
            val fillType = entry.effectiveFillType()
            val normalizedFull = fillType == FuelFillType.FULL_TANK
            val safeLiters = entry.liters.coerceAtLeast(0.0)

            var computedKmpl: Double? = null

            when (fillType) {
                FuelFillType.FULL_TANK -> {
                    val baseOdo = lastFullOdo
                    val dist = if (baseOdo != null) (entry.odometerKm - baseOdo).coerceAtLeast(0.0) else 0.0
                    val totalSegmentLiters = litersSinceFull + safeLiters
                    if (baseOdo != null && dist > 1.0 && totalSegmentLiters > 0.0) {
                        computedKmpl = dist / totalSegmentLiters
                    }
                    lastFullOdo = entry.odometerKm
                    litersSinceFull = 0.0

                    if (lastReserveOdo != null && safeLiters > 0.0) {
                        litersSinceReserve += safeLiters
                    }
                }
                FuelFillType.FROM_RESERVE -> {
                    if (lastFullOdo != null && safeLiters > 0.0) {
                        litersSinceFull += safeLiters
                    }
                    val prevResOdo = lastReserveOdo
                    val dist = if (prevResOdo != null) (entry.odometerKm - prevResOdo).coerceAtLeast(0.0) else 0.0
                    if (prevResOdo != null && dist > 1.0 && litersSinceReserve > 0.0) {
                        computedKmpl = dist / litersSinceReserve
                    }
                    lastReserveOdo = entry.odometerKm
                    litersSinceReserve = safeLiters
                }
                FuelFillType.PARTIAL -> {
                    if (lastFullOdo != null && safeLiters > 0.0) {
                        litersSinceFull += safeLiters
                    }
                    if (lastReserveOdo != null && safeLiters > 0.0) {
                        litersSinceReserve += safeLiters
                    }
                }
            }

            computedAsc.add(
                entry.copy(
                    calculatedKmpl = computedKmpl,
                    isFullTank = normalizedFull,
                    fillType = fillType
                )
            )
        }

        return computedAsc.asReversed()
    }

    /**
     * Computes summary statistics across fuel log entries.
     * Uses exact closed segments when present; otherwise falls back to a rolling estimated mileage
     * across chronological spans so riders who do partial fills still get an actionable average.
     */
    fun computeStats(list: List<FuelEntry>): FuelStats {
        if (list.isEmpty()) return FuelStats(0.0, 0.0, 0.0)

        val totalSpent = list.sumOf { it.totalCostInr.coerceAtLeast(0.0) }
        val totalLiters = list.sumOf { it.liters.coerceAtLeast(0.0) }
        val weightedAvgPrice = if (totalLiters > 0.0 && totalSpent > 0.0) {
            totalSpent / totalLiters
        } else {
            val prices = list.map { it.effectivePricePerLiter() }.filter { it > 0.0 }
            if (prices.isNotEmpty()) prices.average() else 0.0
        }

        var validKmplCount = 0
        var kmplSum = 0.0
        for (e in list) {
            val kmpl = e.calculatedKmpl
            if (kmpl != null && kmpl > MIN_VALID_KMPL && kmpl < MAX_VALID_KMPL) {
                kmplSum += kmpl
                validKmplCount++
            }
        }

        if (list.size < 2) {
            val exact = if (validKmplCount > 0) kmplSum / validKmplCount else 0.0
            return FuelStats(
                averageKmpl = exact,
                totalSpentInr = totalSpent,
                costPerKm = 0.0,
                isEstimatedMileage = false,
                exactSegmentCount = validKmplCount,
                averagePricePerLiter = weightedAvgPrice,
                totalLiters = totalLiters
            )
        }

        val sortedAsc = list.sortedWith(compareBy<FuelEntry>({ it.timestampMs }, { it.odometerKm }))
        val minOdo = sortedAsc.minOf { it.odometerKm }
        val maxOdo = sortedAsc.maxOf { it.odometerKm }
        val totalDistance = (maxOdo - minOdo).coerceAtLeast(0.0)
        val costOverSpan = sortedAsc.drop(1).sumOf { it.totalCostInr.coerceAtLeast(0.0) }
        val costPerKm = if (totalDistance > 1.0) costOverSpan / totalDistance else 0.0

        var avgKmpl = if (validKmplCount > 0) kmplSum / validKmplCount else 0.0
        var isEstimated = false

        if (validKmplCount == 0 && totalDistance > 1.0) {
            val litersBeforeLatest = sortedAsc.dropLast(1).sumOf { it.liters.coerceAtLeast(0.0) }
            val candidate1 = if (litersBeforeLatest > 0.0) totalDistance / litersBeforeLatest else 0.0
            if (candidate1 > MIN_VALID_KMPL && candidate1 < MAX_VALID_KMPL) {
                avgKmpl = candidate1
                isEstimated = true
            } else {
                val litersAfterFirst = sortedAsc.drop(1).sumOf { it.liters.coerceAtLeast(0.0) }
                val candidate2 = if (litersAfterFirst > 0.0) totalDistance / litersAfterFirst else 0.0
                if (candidate2 > MIN_VALID_KMPL && candidate2 < MAX_VALID_KMPL) {
                    avgKmpl = candidate2
                    isEstimated = true
                }
            }
        }

        return FuelStats(
            averageKmpl = avgKmpl,
            totalSpentInr = totalSpent,
            costPerKm = costPerKm,
            isEstimatedMileage = isEstimated,
            exactSegmentCount = validKmplCount,
            averagePricePerLiter = weightedAvgPrice,
            totalLiters = totalLiters
        )
    }

    fun litersFromCost(totalCost: Double, pricePerLiter: Double): Double {
        if (totalCost <= 0.0 || pricePerLiter <= 0.0) return 0.0
        return totalCost / pricePerLiter
    }

    fun costFromLiters(liters: Double, pricePerLiter: Double): Double {
        if (liters <= 0.0 || pricePerLiter <= 0.0) return 0.0
        return liters * pricePerLiter
    }

    fun computeFuelStateAfterRefuel(
        currentLiters: Float,
        addedLiters: Double,
        fillType: FuelFillType,
        tankCapacityLiters: Float,
        reserveLiters: Float,
        avgKmpl: Double
    ): FuelTankStateResult {
        val safeCap = tankCapacityLiters.coerceAtLeast(1.0f)
        val effectiveMileage = if (avgKmpl > MIN_VALID_KMPL) avgKmpl else DEFAULT_FALLBACK_KMPL
        val newLiters = when (fillType) {
            FuelFillType.FULL_TANK -> safeCap
            FuelFillType.FROM_RESERVE -> (reserveLiters.coerceAtLeast(0f) + addedLiters.toFloat()).coerceIn(0f, safeCap)
            FuelFillType.PARTIAL -> (currentLiters.coerceAtLeast(0f) + addedLiters.toFloat()).coerceIn(0f, safeCap)
        }
        val percent = ((newLiters / safeCap) * 100f).roundToInt().coerceIn(0, 100)
        val dteKm = (newLiters * effectiveMileage).roundToInt().coerceAtLeast(0)
        return FuelTankStateResult(newLiters, percent, dteKm)
    }

    fun computeFuelDecayAfterDistance(
        currentLiters: Float,
        distanceKm: Double,
        tankCapacityLiters: Float,
        avgKmpl: Double
    ): FuelTankStateResult {
        val safeCap = tankCapacityLiters.coerceAtLeast(1.0f)
        val safeCurrent = currentLiters.coerceIn(0f, safeCap)
        val effectiveMileage = if (avgKmpl > MIN_VALID_KMPL) avgKmpl else DEFAULT_FALLBACK_KMPL
        if (distanceKm <= 0.0 || safeCurrent <= 0f) {
            val pct = ((safeCurrent / safeCap) * 100f).roundToInt().coerceIn(0, 100)
            val dte = (safeCurrent * effectiveMileage).roundToInt().coerceAtLeast(0)
            return FuelTankStateResult(safeCurrent, pct, dte)
        }
        val burned = (distanceKm / effectiveMileage).toFloat()
        val remaining = (safeCurrent - burned).coerceIn(0f, safeCap)
        val pct = ((remaining / safeCap) * 100f).roundToInt().coerceIn(0, 100)
        val dte = (remaining * effectiveMileage).roundToInt().coerceAtLeast(0)
        return FuelTankStateResult(remaining, pct, dte)
    }

    fun validateOdometerInput(
        enteredOdoKm: Double,
        latestEntryOdoKm: Double?,
        bikeOdoKm: Double,
        isEditing: Boolean
    ): String? {
        if (enteredOdoKm <= 0.0) return "Enter a valid odometer reading above 0 km."
        if (!isEditing && latestEntryOdoKm != null && enteredOdoKm + 0.1 < latestEntryOdoKm) {
            return String.format(
                java.util.Locale.US,
                "Below last logged ODO (%.1f km) — confirm if logging an older fill.",
                latestEntryOdoKm
            )
        }
        if (bikeOdoKm > 0.0 && enteredOdoKm - bikeOdoKm > 1000.0) {
            return String.format(
                java.util.Locale.US,
                "ODO is %.0f km ahead of bike ODO — verify digits.",
                enteredOdoKm - bikeOdoKm
            )
        }
        return null
    }

    fun evaluateRiderFuelPrompt(
        bikeOdoKm: Double,
        fuelLiters: Float,
        reserveLiters: Float,
        projectedDteKm: Int,
        lastSyncedTimestampMs: Long,
        nowMs: Long,
        entries: List<FuelEntry>,
        stats: FuelStats
    ): FuelPromptDecision {
        if (fuelLiters > 0f && fuelLiters <= reserveLiters + 0.15f) {
            return FuelPromptDecision(
                type = FuelPromptType.LOW_RESERVE,
                title = String.format(java.util.Locale.US, "Fuel Near Reserve (~%.1f L)", fuelLiters),
                message = "Hit reserve? Log a fill as At Reserve or top up Full Tank to keep DTE and mileage exact.",
                ctaLabel = "Log Refuel"
            )
        }

        val latestEntry = entries.maxByOrNull { it.odometerKm }
        val distanceSinceLastFill = if (latestEntry != null) (bikeOdoKm - latestEntry.odometerKm).coerceAtLeast(0.0) else 0.0

        if (entries.isNotEmpty() && distanceSinceLastFill >= PROMPT_DISTANCE_THRESHOLD_KM) {
            return FuelPromptDecision(
                type = FuelPromptType.SYNC_STALE_OR_PARTIAL,
                title = String.format(java.util.Locale.US, "%.0f km Since Last Fuel Log", distanceSinceLastFill),
                message = "Update your cluster DTE/bars or log your latest refuel so range estimates stay accurate.",
                ctaLabel = "Sync / Refuel"
            )
        }

        if (entries.isNotEmpty() && stats.isEstimatedMileage && stats.averageKmpl > 0.0) {
            return FuelPromptDecision(
                type = FuelPromptType.SYNC_STALE_OR_PARTIAL,
                title = String.format(java.util.Locale.US, "Estimated Mileage ~%.1f km/l", stats.averageKmpl),
                message = "Tap Full Tank or At Reserve on your next fill to lock exact tank-to-tank mileage.",
                ctaLabel = "Log Refuel"
            )
        }

        val syncExpired = lastSyncedTimestampMs > 0L && (nowMs - lastSyncedTimestampMs) >= PROMPT_STALE_SYNC_MS
        if (entries.isNotEmpty() && ((projectedDteKm <= 0 && fuelLiters <= 0f) || syncExpired)) {
            return FuelPromptDecision(
                type = FuelPromptType.SYNC_STALE_OR_PARTIAL,
                title = "Confirm Tank & Local Fuel Rate",
                message = "Quickly sync your fuel gauge or log a fill to keep projected range and spend accurate.",
                ctaLabel = "Sync Now"
            )
        }

        if (entries.isEmpty() && fuelLiters <= 0f) {
            return FuelPromptDecision(
                type = FuelPromptType.NEEDS_INITIAL_SETUP,
                title = "Unlock Live Mileage & DTE",
                message = "Log your next fuel stop with local petrol price to track exact km/l and remaining range.",
                ctaLabel = "Log Refuel"
            )
        }

        return FuelPromptDecision(FuelPromptType.NONE, "", "", "")
    }

    /**
     * Prevents backdated fuel entries from regressing the bike's current odometer.
     */
    fun computeSyncedOdometerAfterAdd(currentBikeOdoKm: Double, newEntryOdoKm: Double): Double =
        maxOf(currentBikeOdoKm, newEntryOdoKm)

    /**
     * Syncs the odometer after editing a fuel entry:
     * - Historical or lower-than-bike edits never regress the current bike odometer.
     * - Correcting an inflated typo on the entry that set the current odometer lowers it back to the
     *   true highest fuel odometer across all remaining entries.
     */
    fun computeSyncedOdometerAfterUpdate(
        currentBikeOdoKm: Double,
        oldEntryOdoKm: Double,
        allUpdatedEntries: List<FuelEntry>
    ): Double {
        val highestFuelOdo = allUpdatedEntries.maxOfOrNull { it.odometerKm } ?: currentBikeOdoKm
        val wasTopOrMatchingBikeOdo =
            kotlin.math.abs(currentBikeOdoKm - oldEntryOdoKm) < 0.11 && oldEntryOdoKm >= highestFuelOdo
        return if (wasTopOrMatchingBikeOdo) {
            highestFuelOdo
        } else {
            maxOf(currentBikeOdoKm, highestFuelOdo)
        }
    }
}

/**
 * Maps between the 8-segment fuel gauge on Bajaj segmented LCD clusters and tank liters.
 *
 * Segment 1 anchors to the cluster's reserve threshold, segment 8 anchors to full tank
 * capacity, and segments 2..7 are evenly spaced between reserve and full.
 */
object FuelSegmentGauge {
    const val TOTAL_SEGMENTS = 8

    fun litersForBar(bar: Int, tankMaxLiters: Float, reserveLiters: Float): Float {
        if (tankMaxLiters <= 0f) return 0f
        val safeReserve = reserveLiters.coerceIn(0f, tankMaxLiters)
        return when (val clampedBar = bar.coerceIn(0, TOTAL_SEGMENTS)) {
            0 -> 0f
            1 -> safeReserve
            TOTAL_SEGMENTS -> tankMaxLiters
            else -> {
                val fraction = (clampedBar - 1).toFloat() / (TOTAL_SEGMENTS - 1).toFloat()
                safeReserve + fraction * (tankMaxLiters - safeReserve)
            }
        }
    }

    fun barsForLiters(liters: Float, tankMaxLiters: Float, reserveLiters: Float): Int {
        if (liters <= 0.05f || tankMaxLiters <= 0f) return 0
        val safeReserve = reserveLiters.coerceIn(0f, tankMaxLiters)
        if (liters >= tankMaxLiters - 0.05f) return TOTAL_SEGMENTS
        if (liters <= safeReserve) return 1
        val span = tankMaxLiters - safeReserve
        if (span <= 0.01f) return TOTAL_SEGMENTS
        val normalized = ((liters - safeReserve) / span).coerceIn(0f, 1f)
        return (1 + kotlin.math.round(normalized * (TOTAL_SEGMENTS - 1)).toInt())
            .coerceIn(1, TOTAL_SEGMENTS)
    }
}
