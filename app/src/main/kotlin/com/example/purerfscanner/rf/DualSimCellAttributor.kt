package com.example.purerfscanner.rf

import android.telephony.CellIdentity
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.NetworkRegistrationInfo
import android.telephony.ServiceState
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.SectorKey

internal data class SimSlotProfile(
    val subscriptionId: Int,
    val slotIndex: Int,
    val carrierDisplayName: String,
    val isWwanRegistered: Boolean,
    val simPlmn: String?,
    val netPlmn: String?,
    val simGroup: CarrierGroup?,
    val netGroup: CarrierGroup?,
    val isManualSelection: Boolean,
    val has5gOrNrData: Boolean,
    val allowedRats: Set<RatType>,
    val registeredSectors: Set<SectorKey> = emptySet(),
    val registeredCellIds: Set<Long> = emptySet()
)

/**
 * Partitions Android's device-wide `TelephonyManager.getAllCellInfo()` pool across active Dual-SIM slots.
 *
 * In AOSP (`PhoneInterfaceManager.getAllCellInfo`), `createForSubscriptionId(subId).allCellInfo`
 * iterates over all `Phone` instances and returns the combined cell list from both SIM slots.
 * This helper deduplicates raw observations and attributes each serving and neighbor cell to the
 * specific SIM slot(s) that actually own it using per-subscription `ServiceState` / `NetworkRegistrationInfo`.
 */
internal object DualSimCellAttributor {

    private const val TRANSPORT_TYPE_WWAN = 1

    private data class DedupKey(
        val rat: RatType,
        val isServing: Boolean,
        val role: ConnectionRole,
        val plmn: String?,
        val arfcn: Int?,
        val pci: Int?,
        val cellId: Long?
    )

    fun isSimWwanRegistered(serviceState: ServiceState?, rawNetworkOperator: String?): Boolean {
        val normNet = PlmnRegistry.normalize(rawNetworkOperator)
        if (serviceState == null) return normNet != null

        val wwanRegs = serviceState.networkRegistrationInfoList
            .filter { it.transportType == TRANSPORT_TYPE_WWAN }
        if (wwanRegs.any { it.isNetworkRegistered }) return true
        if (serviceState.state == ServiceState.STATE_IN_SERVICE) return true
        if (serviceState.state == ServiceState.STATE_OUT_OF_SERVICE ||
            serviceState.state == ServiceState.STATE_POWER_OFF
        ) {
            return false
        }
        return normNet != null && wwanRegs.isEmpty()
    }

    fun extractRegisteredAnchors(serviceState: ServiceState?): Pair<Set<SectorKey>, Set<Long>> {
        if (serviceState == null) return emptySet<SectorKey>() to emptySet()
        val sectors = LinkedHashSet<SectorKey>()
        val cellIds = LinkedHashSet<Long>()
        for (nri in serviceState.networkRegistrationInfoList) {
            if (!nri.isNetworkRegistered || nri.transportType != TRANSPORT_TYPE_WWAN) continue
            extractIdentityAnchor(nri.cellIdentity, sectors, cellIds)
        }
        return sectors to cellIds
    }

    fun extractRegisteredPlmn(serviceState: ServiceState?, fallbackNetworkOperator: String?): String? {
        val fromNri = serviceState?.networkRegistrationInfoList
            ?.firstOrNull { it.isNetworkRegistered && it.transportType == TRANSPORT_TYPE_WWAN && !it.registeredPlmn.isNullOrBlank() }
            ?.registeredPlmn
            ?.let(PlmnRegistry::normalize)
        return fromNri ?: PlmnRegistry.normalize(fallbackNetworkOperator)
    }

    fun deduplicateDeviceObservations(rawPool: List<RawCellObservation>): List<RawCellObservation> {
        if (rawPool.size <= 1) return rawPool
        val merged = LinkedHashMap<DedupKey, RawCellObservation>(rawPool.size)
        for (obs in rawPool) {
            val key = DedupKey(
                rat = obs.rat,
                isServing = obs.isServingOrRegistered,
                role = obs.connectionRole,
                plmn = PlmnRegistry.normalize(obs.primaryPlmn),
                arfcn = obs.arfcn,
                pci = obs.pciOrCode,
                cellId = obs.cellIdentityLong
            )
            val existing = merged[key]
            if (existing == null) {
                merged[key] = obs
            } else {
                val combinedExtras = (existing.additionalPlmns + obs.additionalPlmns).distinct()
                val winner = if ((obs.primaryDbm ?: -999) > (existing.primaryDbm ?: -999)) obs else existing
                merged[key] = winner.copy(additionalPlmns = combinedExtras)
            }
        }
        return merged.values.toList()
    }

    fun attributeToSimSlots(
        dedupedPool: List<RawCellObservation>,
        profiles: List<SimSlotProfile>
    ): Map<Int, List<RawCellObservation>> {
        if (profiles.isEmpty()) return emptyMap()
        if (profiles.size == 1) {
            val only = profiles[0]
            val singleList = dedupedPool
                .filter { it.rat in only.allowedRats }
                .map { obs -> rebindObservation(obs, only, demoteToNeighbor = !only.isWwanRegistered && obs.isServingOrRegistered) }
            return mapOf(only.subscriptionId to singleList)
        }

        val buckets = profiles.associate { it.subscriptionId to ArrayList<RawCellObservation>() }
        val registeredProfiles = profiles.filter { it.isWwanRegistered }

        for (obs in dedupedPool) {
            val cellGroup = resolveRawCellGroup(obs)
            if (obs.isServingOrRegistered) {
                val owners = resolveServingOwners(obs, cellGroup, registeredProfiles)
                if (owners.isNotEmpty()) {
                    for (owner in owners) {
                        if (obs.rat in owner.allowedRats) {
                            buckets.getValue(owner.subscriptionId).add(rebindObservation(obs, owner, demoteToNeighbor = false))
                        }
                    }
                } else {
                    // Stale isRegistered flag belonging to no registered SIM: keep once as a neighbor
                    val fallback = pickNeighborOwner(obs, cellGroup, profiles, registeredProfiles)
                    if (obs.rat in fallback.allowedRats) {
                        buckets.getValue(fallback.subscriptionId).add(rebindObservation(obs, fallback, demoteToNeighbor = true))
                    }
                }
            } else {
                val owner = pickNeighborOwner(obs, cellGroup, profiles, registeredProfiles)
                if (obs.rat in owner.allowedRats) {
                    buckets.getValue(owner.subscriptionId).add(rebindObservation(obs, owner, demoteToNeighbor = false))
                }
            }
        }

        // Normalize per-SIM roles so a secondary registered cell on a SIM with no explicit PRIMARY_SERVING promotes cleanly
        return buckets.mapValues { (_, list) -> normalizeSlotServingRoles(list) }
    }

    private fun resolveServingOwners(
        obs: RawCellObservation,
        cellGroup: CarrierGroup?,
        registeredProfiles: List<SimSlotProfile>
    ): List<SimSlotProfile> {
        if (registeredProfiles.isEmpty()) return emptyList()

        // 1. Exact match against per-SIM NetworkRegistrationInfo.cellIdentity
        val byExactId = registeredProfiles.filter { prof ->
            (obs.cellIdentityLong != null && obs.cellIdentityLong in prof.registeredCellIds) ||
                (obs.sectorKey != null && obs.sectorKey in prof.registeredSectors)
        }
        if (byExactId.isNotEmpty()) return byExactId

        // 2. Carrier group / PLMN match against registered SIMs
        val normPlmn = PlmnRegistry.normalize(obs.primaryPlmn)
        if (normPlmn != null) {
            val byExactPlmn = registeredProfiles.filter { it.netPlmn == normPlmn }
            if (byExactPlmn.isNotEmpty()) return byExactPlmn
        }
        if (cellGroup != null && cellGroup.isConcreteOperator) {
            val byGroup = registeredProfiles.filter { it.netGroup == cellGroup }
            if (byGroup.isNotEmpty()) return byGroup
            // Concrete carrier that NO registered SIM is camped on -> stale cell from an uncamped SIM
            return emptyList()
        }

        // 3. Unlabelled CA / EN-DC SCell (null PLMN on shared spectrum):
        if (registeredProfiles.size == 1) return registeredProfiles

        // Co-sector PCI or 3-sector SSS match against one SIM's registered primary sector
        val pci = obs.pciOrCode
        if (pci != null) {
            val byPci = registeredProfiles.filter { prof ->
                prof.registeredSectors.any { it.pciOrCode == pci || (it.pciOrCode / 3) == (pci / 3) }
            }
            if (byPci.size == 1) return byPci
        }

        if (obs.rat == RatType.NR) {
            val nrCapable = registeredProfiles.filter { it.has5gOrNrData && RatType.NR in it.allowedRats }
            if (nrCapable.size == 1) return nrCapable
        }

        return listOf(registeredProfiles.first())
    }

    private fun pickNeighborOwner(
        obs: RawCellObservation,
        cellGroup: CarrierGroup?,
        allProfiles: List<SimSlotProfile>,
        registeredProfiles: List<SimSlotProfile>
    ): SimSlotProfile {
        if (cellGroup != null && cellGroup.isConcreteOperator) {
            registeredProfiles.firstOrNull { it.netGroup == cellGroup && obs.rat in it.allowedRats }?.let { return it }
            allProfiles.firstOrNull { it.simGroup == cellGroup && obs.rat in it.allowedRats }?.let { return it }
        }
        val pci = obs.pciOrCode
        if (pci != null) {
            registeredProfiles.singleOrNull { prof ->
                obs.rat in prof.allowedRats &&
                    prof.registeredSectors.any { it.pciOrCode == pci || (it.pciOrCode / 3) == (pci / 3) }
            }?.let { return it }
        }
        return allProfiles.firstOrNull { it.isManualSelection && obs.rat in it.allowedRats }
            ?: registeredProfiles.firstOrNull { obs.rat in it.allowedRats }
            ?: allProfiles.first()
    }

    private fun rebindObservation(
        obs: RawCellObservation,
        owner: SimSlotProfile,
        demoteToNeighbor: Boolean
    ): RawCellObservation = obs.copy(
        subscriptionId = owner.subscriptionId,
        simSlotIndex = owner.slotIndex,
        simCarrierName = owner.carrierDisplayName,
        registeredNetworkPlmn = if (owner.isWwanRegistered) owner.netPlmn else null,
        isRegistered = if (demoteToNeighbor) false else obs.isRegistered,
        connectionRole = if (demoteToNeighbor) ConnectionRole.NEIGHBOR else obs.connectionRole
    )

    private fun normalizeSlotServingRoles(cells: List<RawCellObservation>): List<RawCellObservation> {
        if (cells.none { it.isServingOrRegistered } || cells.any { it.connectionRole == ConnectionRole.PRIMARY_SERVING }) {
            return cells
        }
        val bestIdx = cells.indices
            .filter { cells[it].isServingOrRegistered }
            .maxByOrNull { cells[it].primaryDbm ?: -999 }
            ?: return cells
        return cells.mapIndexed { idx, obs ->
            if (idx == bestIdx) obs.copy(connectionRole = ConnectionRole.PRIMARY_SERVING) else obs
        }
    }

    private fun resolveRawCellGroup(obs: RawCellObservation): CarrierGroup? =
        PlmnRegistry.resolve(obs.primaryPlmn)?.group
            ?: obs.additionalPlmns.firstNotNullOfOrNull { PlmnRegistry.resolve(it)?.group }
            ?: SpectrumMath.resolve(obs.rat, obs.arfcn, obs.reportedBands)?.exclusiveCarrier

    private fun extractIdentityAnchor(
        id: CellIdentity?,
        sectors: MutableSet<SectorKey>,
        cellIds: MutableSet<Long>
    ) {
        when (id) {
            is CellIdentityNr -> {
                val arfcn = id.nrarfcn.takeIf { it > 0 && it != CellInfo.UNAVAILABLE && it != Int.MAX_VALUE }
                val pci = id.pci.takeIf { it in 0..1007 }
                val nci = id.nci.takeIf { it > 0L && it != CellInfo.UNAVAILABLE_LONG && it != Long.MAX_VALUE }
                if (arfcn != null && pci != null) sectors += SectorKey(RatType.NR, arfcn, pci)
                if (nci != null) cellIds += nci
            }
            is CellIdentityLte -> {
                val arfcn = id.earfcn.takeIf { it in 0..262143 }
                val pci = id.pci.takeIf { it in 0..503 }
                val ci = id.ci.takeIf { it in 1..0xFFFFFFF }?.toLong()
                if (arfcn != null && pci != null) sectors += SectorKey(RatType.LTE, arfcn, pci)
                if (ci != null) cellIds += ci
            }
            is CellIdentityWcdma -> {
                val arfcn = id.uarfcn.takeIf { it in 0..16383 }
                val psc = id.psc.takeIf { it in 0..511 }
                val cid = id.cid.takeIf { it in 1..0xFFFFFFF }?.toLong()
                if (arfcn != null && psc != null) sectors += SectorKey(RatType.WCDMA, arfcn, psc)
                if (cid != null) cellIds += cid
            }
            is CellIdentityGsm -> {
                val arfcn = id.arfcn.takeIf { it in 0..1023 }
                val bsic = id.bsic.takeIf { it in 0..63 }
                val cid = id.cid.takeIf { it in 1..0xFFFF }?.toLong()
                if (arfcn != null && bsic != null) sectors += SectorKey(RatType.GSM, arfcn, bsic)
                if (cid != null) cellIds += cid
            }
        }
    }
}
