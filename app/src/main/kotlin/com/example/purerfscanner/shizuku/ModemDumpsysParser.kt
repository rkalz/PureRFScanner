package com.example.purerfscanner.shizuku

import android.os.Build
import android.os.Process
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Shell location grant helper and pre-compiled `dumpsys` parsers for `PhysicalChannelConfig`
 * and AOSP `SatelliteController` telemetry.
 */
internal object ModemDumpsysParser {

    private val BW_REGEX = Regex("(?:mCellBandwidthDownlinkKhz|cellBandwidthDownlinkKhz)=(\\d+)")
    private val RAT_REGEX = Regex("(?:mNetworkType|networkType)=([A-Za-z0-9_]+)")
    private val BAND_REGEX = Regex("(?:mBand|band)=(\\d+)")
    private val CH_REGEX = Regex("(?:mDownlinkChannelNumber|downlinkChannelNumber)=(\\d+)")
    private val PCI_REGEX = Regex("(?:mPhysicalCellId|physicalCellId)=(\\d+)")
    private val STATUS_REGEX = Regex("(?:mConnectionStatus|connectionStatus)=([A-Za-z0-9_]+)")
    private val SAT_MODEM_STATE_REGEX = Regex("mSatelliteModemState\\s*=\\s*(-?\\d+)")

    private val SATELLITE_DUMP_KEYWORDS = listOf(
        "mIsSatelliteSupported",
        "isSatelliteSupported",
        "mIsSatelliteEnabled",
        "mNtnSignalStrength",
        "NT_RADIO_TECHNOLOGY",
        "mSupportedRadioTechnologies",
        "isUsingNonTerrestrialNetwork"
    )

    private val SATELLITE_STATE_NAMES = mapOf(
        -1 to "SATELLITE_MODEM_STATE_UNKNOWN(-1)",
        0 to "SATELLITE_MODEM_STATE_IDLE(0)",
        1 to "SATELLITE_MODEM_STATE_LISTENING(1)",
        2 to "SATELLITE_MODEM_STATE_DATAGRAM_TRANSFERRING(2)",
        3 to "SATELLITE_MODEM_STATE_DATAGRAM_RETRYING(3)",
        4 to "SATELLITE_MODEM_STATE_OFF(4)",
        5 to "SATELLITE_MODEM_STATE_UNAVAILABLE(5)",
        6 to "SATELLITE_MODEM_STATE_NOT_CONNECTED(6)",
        7 to "SATELLITE_MODEM_STATE_CONNECTED(7)",
        8 to "SATELLITE_MODEM_STATE_ENABLING_SATELLITE(8)",
        9 to "SATELLITE_MODEM_STATE_DISABLING_SATELLITE(9)"
    )

    fun grantShellLocationPermissions(callingPkg: String): Pair<Boolean, String> {
        val commands = listOf(
            arrayOf("/system/bin/cmd", "package", "grant", callingPkg, "android.permission.ACCESS_FINE_LOCATION"),
            arrayOf("/system/bin/cmd", "package", "grant", callingPkg, "android.permission.ACCESS_COARSE_LOCATION"),
            arrayOf("/system/bin/cmd", "package", "grant", callingPkg, "android.permission.ACCESS_BACKGROUND_LOCATION"),
            arrayOf("/system/bin/cmd", "appops", "set", callingPkg, "FINE_LOCATION", "allow"),
            arrayOf("/system/bin/cmd", "appops", "set", callingPkg, "COARSE_LOCATION", "allow"),
            arrayOf("/system/bin/cmd", "appops", "set", "--uid", callingPkg, "FINE_LOCATION", "allow"),
            arrayOf("/system/bin/cmd", "appops", "set", "--uid", callingPkg, "COARSE_LOCATION", "allow")
        )
        var okCount = 0
        for (cmd in commands) {
            runCatching {
                val proc = Runtime.getRuntime().exec(cmd)
                if (proc.waitFor(1500, TimeUnit.MILLISECONDS) && proc.exitValue() == 0) {
                    okCount++
                }
            }
        }
        val locMode = runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("/system/bin/settings", "get", "secure", "location_mode"))
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readLine()?.trim().orEmpty() }
            proc.waitFor(1000, TimeUnit.MILLISECONDS)
            out
        }.getOrDefault("?")

        return (okCount >= 3) to "ops=$okCount locMode=$locMode"
    }

    fun parsePhysicalChannelsFromDumpsys(): String = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("/system/bin/dumpsys", "telephony.registry"))
        val matchingLines = mutableListOf<String>()
        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
            reader.forEachLine { rawLine ->
                val trimmed = rawLine.trim()
                if (trimmed.contains("PhysicalChannelConfig") &&
                    trimmed.contains("BandwidthDownlinkKhz", ignoreCase = true)
                ) {
                    matchingLines += trimmed
                }
            }
        }
        proc.waitFor(2, TimeUnit.SECONDS)
        parsePhysicalChannelLines(matchingLines)
    }.getOrDefault("")

    internal fun parsePhysicalChannelLines(lines: List<String>): String {
        val tokens = linkedSetOf<String>()
        for (raw in lines) {
            for (chunk in raw.split("PhysicalChannelConfig")) {
                val bw = BW_REGEX.find(chunk)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if (bw !in 1..400000) continue
                tokens += RilIpcCodec.encodePhysicalChannelToken(
                    rat = RAT_REGEX.find(chunk)?.groupValues?.get(1).orEmpty(),
                    band = BAND_REGEX.find(chunk)?.groupValues?.get(1).orEmpty(),
                    channel = CH_REGEX.find(chunk)?.groupValues?.get(1).orEmpty(),
                    pci = PCI_REGEX.find(chunk)?.groupValues?.get(1).orEmpty(),
                    bandwidthKhz = bw,
                    status = STATUS_REGEX.find(chunk)?.groupValues?.get(1).orEmpty()
                )
            }
        }
        return tokens.joinToString(";")
    }

    fun buildModemDiagnosticsSnapshot(
        activeScanId: Int,
        activeScanSubId: Int,
        shellPermDiag: String
    ): String {
        val pkg = TelephonyBinderBridge.callerPackageForUid()
        val activeSubs = TelephonyBinderBridge.queryActiveSubscriptions(pkg)
        val oppSubs = TelephonyBinderBridge.queryOpportunisticSubscriptions(pkg)

        return buildString {
            append("UID=${Process.myUid()} pkg=$pkg scanId=$activeScanId $shellPermDiag")
            append(" | Subs=${activeSubs.size} (opp=${oppSubs.size})")
            for (sub in activeSubs) {
                val port = if (Build.VERSION.SDK_INT >= 33) " port=${sub.portIndex}" else ""
                val kind = if (sub.isOpportunistic) "OPP" else "PRI"
                append("\n• subId=${sub.subscriptionId} slot=${sub.simSlotIndex}$port [$kind] SIM=${sub.mccString}-${sub.mncString}")
            }

            val subToCheck = activeSubs.firstOrNull()?.subscriptionId ?: activeScanSubId
            val satPlmns = TelephonyBinderBridge.queryCarrierSatellitePlmns(
                TelephonyBinderBridge.obtainITelephony(),
                subToCheck
            )
            if (satPlmns.isNotEmpty()) {
                append("\nCarrierSatPlmns: ").append(satPlmns.joinToString(", "))
            }

            appendSatelliteControllerDump(this)
        }.trim()
    }

    private fun appendSatelliteControllerDump(sb: StringBuilder) {
        runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("/system/bin/dumpsys", "phone"))
            val hits = mutableListOf<String>()
            var modemStateCode: Int? = null
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                reader.forEachLine { rawLine ->
                    val line = rawLine.trim()
                    if (modemStateCode == null && "mSatelliteModemState" in line) {
                        modemStateCode = SAT_MODEM_STATE_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    }
                    if (hits.size < 6 && line.length < 135 &&
                        SATELLITE_DUMP_KEYWORDS.any { line.contains(it, ignoreCase = true) }
                    ) {
                        hits += line
                    }
                }
            }
            proc.waitFor(2, TimeUnit.SECONDS)
            if (modemStateCode != null) {
                val label = SATELLITE_STATE_NAMES[modemStateCode] ?: "SATELLITE_MODEM_STATE_$modemStateCode"
                sb.append("\nNTN State: ").append(label)
            }
            if (hits.isNotEmpty()) {
                sb.append("\nSatelliteController: ").append(hits.distinct().joinToString(" | "))
            }
        }
    }
}
