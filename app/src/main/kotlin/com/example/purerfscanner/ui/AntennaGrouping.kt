package com.example.purerfscanner.ui

import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.InferenceTier
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import com.example.purerfscanner.rf.PlmnRegistry

enum class SimFilter { ALL, SIM_1, SIM_2 }
enum class RoleFilter { ALL, SERVING, NEIGHBORS }

private const val MISSING_DBM_SORT_FLOOR = -9999

data class MnoAntennaGroup(
    val carrierGroup: CarrierGroup,
    val displayName: String,
    val isConnected: Boolean,
    val strongestDbm: Int?,
    val headerDbm: Int?,
    val cells: List<ResolvedAntennaCell>
)

fun filterAntennaCells(
    allCells: List<ResolvedAntennaCell>,
    simFilter: SimFilter = SimFilter.ALL,
    roleFilter: RoleFilter = RoleFilter.ALL,
    ratFilter: RatType? = null,
    tierFilter: InferenceTier? = null,
    deduplicateCrossSimTwins: Boolean = false
): List<ResolvedAntennaCell> {
    val filtered = allCells.filter { cell ->
        val simOk = when (simFilter) {
            SimFilter.ALL -> true
            SimFilter.SIM_1 -> cell.raw.simSlotIndex == 0
            SimFilter.SIM_2 -> cell.raw.simSlotIndex == 1
        }
        val roleOk = when (roleFilter) {
            RoleFilter.ALL -> true
            RoleFilter.SERVING -> cell.raw.connectionRole.isServing
            RoleFilter.NEIGHBORS -> cell.raw.connectionRole == ConnectionRole.NEIGHBOR
        }
        val ratOk = ratFilter == null || cell.raw.rat == ratFilter
        val tierOk = tierFilter == null || cell.inference.tier == tierFilter
        simOk && roleOk && ratOk && tierOk
    }
    if (!deduplicateCrossSimTwins) return filtered

    val seenSectors = HashSet<Any>()
    return filtered.filter { cell ->
        val key: Any = cell.raw.sectorKey ?: cell.idKey
        seenSectors.add(key)
    }
}

fun groupAndSortAntennae(
    cells: List<ResolvedAntennaCell>,
    subscriptions: List<SimSubscriptionSnapshot> = emptyList()
): List<MnoAntennaGroup> {
    if (cells.isEmpty()) return emptyList()

    val connectedBySub = subscriptions
        .filter { it.servingCount > 0 || !it.networkPlmn.isNullOrBlank() }
        .mapNotNull { it.networkPlmn }
        .mapNotNull { PlmnRegistry.resolve(it)?.group }
        .toSet()

    return cells
        .groupBy { it.inference.primaryGroup }
        .map { (group, groupCells) ->
            val sortedCells = groupCells.sortedWith(
                compareBy<ResolvedAntennaCell>(
                    { servingRank(it) },
                    { -(it.raw.primaryDbm ?: MISSING_DBM_SORT_FLOOR) },
                    { if (it.raw.arfcn != null) 0 else 1 },
                    { it.raw.rat.ordinal },
                    { it.inference.spectrum?.bandNumber ?: Int.MAX_VALUE },
                    { it.raw.pciOrCode ?: Int.MAX_VALUE }
                )
            )
            val isConnected = sortedCells.any { it.raw.isServingOrRegistered } || group in connectedBySub
            val strongestDbm = sortedCells.mapNotNull { it.raw.primaryDbm }.maxOrNull()
            val primaryServingDbm = sortedCells.firstOrNull {
                it.raw.connectionRole == ConnectionRole.PRIMARY_SERVING && it.raw.primaryDbm != null
            }?.raw?.primaryDbm
            val anyServingDbm = sortedCells.firstOrNull {
                it.raw.isServingOrRegistered && it.raw.primaryDbm != null
            }?.raw?.primaryDbm
            val headerDbm = if (isConnected) (primaryServingDbm ?: anyServingDbm ?: strongestDbm) else strongestDbm

            MnoAntennaGroup(
                carrierGroup = group,
                displayName = group.displayName,
                isConnected = isConnected,
                strongestDbm = strongestDbm,
                headerDbm = headerDbm,
                cells = sortedCells
            )
        }
        .sortedWith(
            compareBy<MnoAntennaGroup>(
                { !it.isConnected },
                { -(it.strongestDbm ?: MISSING_DBM_SORT_FLOOR) },
                { it.displayName }
            )
        )
}

private fun servingRank(cell: ResolvedAntennaCell): Int = when (cell.raw.connectionRole) {
    ConnectionRole.PRIMARY_SERVING -> 0
    ConnectionRole.SECONDARY_SERVING -> 1
    ConnectionRole.NEIGHBOR -> if (cell.raw.isRegistered) 1 else 2
}
