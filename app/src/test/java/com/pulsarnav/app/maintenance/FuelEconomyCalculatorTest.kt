package com.pulsarnav.app.maintenance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FuelEconomyCalculatorTest {

    @Test
    fun recalculateChainedStats_chainsPartialFillsIntoNextFullFill() {
        val base = FuelEntry(id = "1", timestampMs = 1_000L, odometerKm = 1000.0, liters = 8.0, totalCostInr = 800.0, calculatedKmpl = null, isFullTank = true)
        val partial = FuelEntry(id = "2", timestampMs = 2_000L, odometerKm = 1150.0, liters = 3.0, totalCostInr = 300.0, calculatedKmpl = null, isFullTank = false)
        val closingFull = FuelEntry(id = "3", timestampMs = 3_000L, odometerKm = 1350.0, liters = 7.0, totalCostInr = 700.0, calculatedKmpl = null, isFullTank = true)

        val result = FuelEconomyCalculator.recalculateChainedStats(listOf(closingFull, base, partial))
        assertEquals(listOf("3", "2", "1"), result.map { it.id })

        // Distance = 1350 - 1000 = 350 km; liters burned = 3.0 (partial) + 7.0 (closing) = 10.0L -> 35.0 km/l
        assertEquals(35.0, result[0].calculatedKmpl!!, 0.001)
        assertNull(result[1].calculatedKmpl)
        assertNull(result[2].calculatedKmpl)

        val stats = FuelEconomyCalculator.computeStats(result)
        assertEquals(35.0, stats.averageKmpl, 0.001)
        assertEquals(1800.0, stats.totalSpentInr, 0.001)
        // Cost over span excludes baseline fill (1000.0 over 350 km)
        assertEquals(1000.0 / 350.0, stats.costPerKm, 0.001)
    }

    @Test
    fun computeStats_sameOdometerReturnsZeroCostPerKm() {
        val e1 = FuelEntry(id = "1", timestampMs = 1_000L, odometerKm = 5000.0, liters = 5.0, totalCostInr = 500.0, calculatedKmpl = null, isFullTank = true)
        val e2 = FuelEntry(id = "2", timestampMs = 2_000L, odometerKm = 5000.0, liters = 5.0, totalCostInr = 500.0, calculatedKmpl = null, isFullTank = true)

        val recalculated = FuelEconomyCalculator.recalculateChainedStats(listOf(e1, e2))
        val stats = FuelEconomyCalculator.computeStats(recalculated)
        assertEquals(0.0, stats.averageKmpl, 0.001)
        assertEquals(0.0, stats.costPerKm, 0.001)
    }

    @Test
    fun computeSyncedOdometer_preventsBackdatedRegressionAndAllowsTopTypoFix() {
        assertEquals(2500.0, FuelEconomyCalculator.computeSyncedOdometerAfterAdd(2500.0, 1800.0), 0.001)
        assertEquals(2620.0, FuelEconomyCalculator.computeSyncedOdometerAfterAdd(2500.0, 2620.0), 0.001)

        val e1 = FuelEntry("1", 1_000L, 1000.0, 5.0, 500.0, null, true)
        val e2 = FuelEntry("2", 2_000L, 1250.0, 5.0, 500.0, null, true)

        // Editing an older historical entry never pulls down current bike ODO
        assertEquals(
            1250.0,
            FuelEconomyCalculator.computeSyncedOdometerAfterUpdate(
                currentBikeOdoKm = 1250.0,
                oldEntryOdoKm = 1000.0,
                allUpdatedEntries = listOf(e2, e1.copy(odometerKm = 990.0))
            ),
            0.001
        )

        // Correcting a typo on the top entry that matched the current bike ODO restores true highest ODO
        assertEquals(
            1250.0,
            FuelEconomyCalculator.computeSyncedOdometerAfterUpdate(
                currentBikeOdoKm = 9250.0,
                oldEntryOdoKm = 9250.0,
                allUpdatedEntries = listOf(e2, e1)
            ),
            0.001
        )

        // If GPS trips already pushed ODO past that entry, keep higher GPS ODO
        assertEquals(
            1400.0,
            FuelEconomyCalculator.computeSyncedOdometerAfterUpdate(
                currentBikeOdoKm = 1400.0,
                oldEntryOdoKm = 1250.0,
                allUpdatedEntries = listOf(e2.copy(odometerKm = 1240.0), e1)
            ),
            0.001
        )
    }

    @Test
    fun recalculateChainedStats_reserveToReserveUsesOpeningAndIntermediateLiters() {
        val openReserve = FuelEntry(
            id = "r1", timestampMs = 1_000L, odometerKm = 2000.0,
            liters = 5.0, totalCostInr = 520.0, calculatedKmpl = null,
            isFullTank = false, pricePerLiter = 104.0, fillType = FuelFillType.FROM_RESERVE
        )
        val midPartial = FuelEntry(
            id = "p1", timestampMs = 2_000L, odometerKm = 2140.0,
            liters = 2.0, totalCostInr = 208.0, calculatedKmpl = null,
            isFullTank = false, pricePerLiter = 104.0, fillType = FuelFillType.PARTIAL
        )
        val nextReserve = FuelEntry(
            id = "r2", timestampMs = 3_000L, odometerKm = 2280.0,
            liters = 6.0, totalCostInr = 624.0, calculatedKmpl = null,
            isFullTank = false, pricePerLiter = 104.0, fillType = FuelFillType.FROM_RESERVE
        )

        val result = FuelEconomyCalculator.recalculateChainedStats(listOf(nextReserve, openReserve, midPartial))
        assertEquals(listOf("r2", "p1", "r1"), result.map { it.id })
        // 280 km burned 5.0 + 2.0 = 7.0 L -> 40.0 km/l exact
        assertEquals(40.0, result[0].calculatedKmpl!!, 0.001)
        assertNull(result[1].calculatedKmpl)
        assertNull(result[2].calculatedKmpl)

        val stats = FuelEconomyCalculator.computeStats(result)
        assertFalse(stats.isEstimatedMileage)
        assertEquals(40.0, stats.averageKmpl, 0.001)
        assertEquals(104.0, stats.averagePricePerLiter, 0.001)
    }

    @Test
    fun computeStats_partialFillsOnlyProducesRollingEstimatedMileage() {
        val p1 = FuelEntry("p1", 1_000L, 1000.0, 3.0, 315.0, null, isFullTank = false, pricePerLiter = 105.0, fillType = FuelFillType.PARTIAL)
        val p2 = FuelEntry("p2", 2_000L, 1110.0, 3.0, 315.0, null, isFullTank = false, pricePerLiter = 105.0, fillType = FuelFillType.PARTIAL)
        val p3 = FuelEntry("p3", 3_000L, 1210.0, 2.5, 262.5, null, isFullTank = false, pricePerLiter = 105.0, fillType = FuelFillType.PARTIAL)

        val recalculated = FuelEconomyCalculator.recalculateChainedStats(listOf(p1, p2, p3))
        val stats = FuelEconomyCalculator.computeStats(recalculated)

        assertTrue(stats.isEstimatedMileage)
        assertEquals(0, stats.exactSegmentCount)
        // Span 210 km across 6.0 L (p1 + p2 burned before arrival at p3) = 35.0 km/l
        assertEquals(35.0, stats.averageKmpl, 0.001)
        assertEquals(105.0, stats.averagePricePerLiter, 0.001)
    }

    @Test
    fun bidirectionalCostAndLiters_andFuelDecayMathWorkAccurately() {
        assertEquals(5.0, FuelEconomyCalculator.litersFromCost(525.0, 105.0), 0.001)
        assertEquals(525.0, FuelEconomyCalculator.costFromLiters(5.0, 105.0), 0.001)
        assertEquals(0.0, FuelEconomyCalculator.litersFromCost(500.0, 0.0), 0.001)

        // Reserve refuel sets tank = reserve (2.2L) + 5.0L = 7.2L
        val afterReserveFill = FuelEconomyCalculator.computeFuelStateAfterRefuel(
            currentLiters = 1.5f,
            addedLiters = 5.0,
            fillType = FuelFillType.FROM_RESERVE,
            tankCapacityLiters = 12.0f,
            reserveLiters = 2.2f,
            avgKmpl = 35.0
        )
        assertEquals(7.2f, afterReserveFill.newLiters, 0.01f)
        assertEquals(60, afterReserveFill.newPercent)
        assertEquals(252, afterReserveFill.newDteKm)

        // Ride 70 km at 35 km/l -> burns 2.0 L -> 5.2 L remaining, 182 km DTE
        val afterRide = FuelEconomyCalculator.computeFuelDecayAfterDistance(
            currentLiters = afterReserveFill.newLiters,
            distanceKm = 70.0,
            tankCapacityLiters = 12.0f,
            avgKmpl = 35.0
        )
        assertEquals(5.2f, afterRide.newLiters, 0.01f)
        assertEquals(43, afterRide.newPercent)
        assertEquals(182, afterRide.newDteKm)
    }

    @Test
    fun odometerValidationAndRiderPromptsTriggerCorrectPriorities() {
        assertNotNull(FuelEconomyCalculator.validateOdometerInput(1200.0, 1500.0, 1500.0, isEditing = false))
        assertNull(FuelEconomyCalculator.validateOdometerInput(1200.0, 1500.0, 1500.0, isEditing = true))
        assertNotNull(FuelEconomyCalculator.validateOdometerInput(4000.0, 1500.0, 1500.0, isEditing = false))
        assertNull(FuelEconomyCalculator.validateOdometerInput(1650.0, 1500.0, 1650.0, isEditing = false))

        val partialStats = FuelStats(averageKmpl = 36.0, totalSpentInr = 600.0, costPerKm = 3.0, isEstimatedMileage = true)
        val entries = listOf(FuelEntry("1", 1000L, 1000.0, 3.0, 300.0, null, isFullTank = false))

        // Low reserve beats estimated-mileage nudge
        val reservePrompt = FuelEconomyCalculator.evaluateRiderFuelPrompt(
            bikeOdoKm = 1100.0,
            fuelLiters = 2.1f,
            reserveLiters = 2.2f,
            projectedDteKm = 70,
            lastSyncedTimestampMs = 10_000L,
            nowMs = 20_000L,
            entries = entries,
            stats = partialStats
        )
        assertEquals(FuelPromptType.LOW_RESERVE, reservePrompt.type)

        // Healthy tank with partial-only history prompts to confirm full/reserve fill
        val estPrompt = FuelEconomyCalculator.evaluateRiderFuelPrompt(
            bikeOdoKm = 1100.0,
            fuelLiters = 6.0f,
            reserveLiters = 2.2f,
            projectedDteKm = 210,
            lastSyncedTimestampMs = 10_000L,
            nowMs = 20_000L,
            entries = entries,
            stats = partialStats
        )
        assertEquals(FuelPromptType.SYNC_STALE_OR_PARTIAL, estPrompt.type)
    }

    @Test
    fun `FuelSegmentGauge maps 8 bars with reserve anchor and round-trips cleanly`() {
        val tankMax = 12.0f
        val reserve = 2.4f

        assertEquals(0f, FuelSegmentGauge.litersForBar(0, tankMax, reserve), 0.001f)
        assertEquals(2.4f, FuelSegmentGauge.litersForBar(1, tankMax, reserve), 0.001f)
        assertEquals(12.0f, FuelSegmentGauge.litersForBar(8, tankMax, reserve), 0.001f)

        for (bar in 1..FuelSegmentGauge.TOTAL_SEGMENTS) {
            val liters = FuelSegmentGauge.litersForBar(bar, tankMax, reserve)
            assertEquals(bar, FuelSegmentGauge.barsForLiters(liters, tankMax, reserve))
        }

        assertEquals(0, FuelSegmentGauge.barsForLiters(0f, tankMax, reserve))
        assertEquals(1, FuelSegmentGauge.barsForLiters(1.2f, tankMax, reserve))
        assertEquals(8, FuelSegmentGauge.barsForLiters(12.5f, tankMax, reserve))
    }
}
