package com.example.purerfscanner.rf

import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.rf.RfResourceTables.nullIfDash

data class PlmnInfo(
    val plmn: String,
    val operatorName: String,
    val group: CarrierGroup,
    val isSatellite: Boolean = group.isSatelliteNtnOperator,
    val plmnOwner: String = operatorName
)

/**
 * Physical Infrastructure-Only PLMN Registry backed by `rf/plmns.tsv` and `rf/alpha_aliases.tsv`.
 * Maps each PLMN both to the physical RAN operator radiating the signal ([PlmnInfo.operatorName])
 * and to the HNI/PLMN registrant ([PlmnInfo.plmnOwner], e.g. `312-190 (T-Mobile)` on Starlink D2C).
 */
object PlmnRegistry {

    private data class CatalogEntry(
        val operatorName: String,
        val group: CarrierGroup,
        val isSatellite: Boolean,
        val plmnOwner: String
    )

    private val exactMap: Map<String, CatalogEntry> by lazy {
        buildMap {
            for (cols in RfResourceTables.readTsv("rf/plmns.tsv", expectedMinCols = 4)) {
                val name = cols[0]
                val group = CarrierGroup.valueOf(cols[1])
                val isSat = cols[2].toBooleanStrictOrNull() ?: group.isSatelliteNtnOperator
                val owner = cols.getOrNull(4)?.nullIfDash() ?: name
                val entry = CatalogEntry(name, group, isSat, owner)
                for (rawCode in cols[3].split(',')) {
                    val norm = normalize(rawCode) ?: continue
                    put(norm, entry)
                }
            }
        }
    }

    private data class AlphaAliasRules(
        val ignoredMvnoTokens: List<String>,
        val groupMatchers: List<Pair<CarrierGroup, List<String>>>
    )

    private val alphaRules: AlphaAliasRules by lazy {
        val ignored = mutableListOf<String>()
        val matchers = mutableListOf<Pair<CarrierGroup, List<String>>>()
        for (cols in RfResourceTables.readTsv("rf/alpha_aliases.tsv", expectedMinCols = 3)) {
            val kind = cols[0]
            val tokens = cols[2].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (kind == "IGNORE_MVNO") {
                ignored += tokens
            } else if (kind == "MATCH_GROUP") {
                matchers += CarrierGroup.valueOf(cols[1]) to tokens
            }
        }
        AlphaAliasRules(ignored, matchers)
    }

    val canonicalPlmns: Set<String> by lazy {
        CarrierGroup.entries.mapNotNull { it.canonicalPlmn }.toSet()
    }

    fun isKnownSatellitePlmn(rawPlmn: String?): Boolean {
        val norm = normalize(rawPlmn) ?: return false
        return exactMap[norm]?.isSatellite == true
    }

    fun normalize(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
        if ('-' in cleaned) {
            val parts = cleaned.split('-')
            if (parts.size == 2 &&
                parts[0].length == 3 &&
                parts[1].length in 2..3 &&
                parts[0].all { it.isDigit() } &&
                parts[1].all { it.isDigit() }
            ) {
                return if (parts[0] == "000") null else "${parts[0]}-${parts[1]}"
            }
        }
        val digits = cleaned.filter { it.isDigit() }
        if (digits.length !in 5..6) return null
        val mcc = digits.substring(0, 3)
        return if (mcc == "000") null else "$mcc-${digits.substring(3)}"
    }

    fun resolve(rawPlmn: String?, fallbackAlpha: String? = null): PlmnInfo? {
        val norm = normalize(rawPlmn) ?: return null
        lookupExactOrZeroPadded(norm)?.let { entry ->
            return PlmnInfo(
                plmn = norm,
                operatorName = entry.operatorName,
                group = entry.group,
                isSatellite = entry.isSatellite,
                plmnOwner = entry.plmnOwner
            )
        }

        val cleanAlpha = sanitizeAlpha(fallbackAlpha, norm)
        val inferredGroup = if (cleanAlpha == null) {
            CarrierGroup.UNKNOWN
        } else {
            alphaRules.groupMatchers.firstOrNull { (_, tokens) ->
                tokens.any { cleanAlpha.contains(it, ignoreCase = true) }
            }?.first ?: CarrierGroup.OTHER
        }

        val displayName = if (inferredGroup.isConcreteOperator && inferredGroup != CarrierGroup.OTHER) {
            inferredGroup.displayName
        } else {
            cleanAlpha ?: CarrierGroup.UNKNOWN.displayName
        }
        return PlmnInfo(
            plmn = norm,
            operatorName = displayName,
            group = inferredGroup,
            plmnOwner = displayName
        )
    }

    /**
     * Formats a PLMN code alongside its registered owner, e.g. `"312-190 (T-Mobile)"`.
     */
    fun formatWithOwner(rawPlmn: String?, fallbackAlpha: String? = null): String {
        val norm = normalize(rawPlmn) ?: return rawPlmn?.trim().orEmpty()
        val info = resolve(norm, fallbackAlpha) ?: return norm
        return "$norm (${info.plmnOwner})"
    }

    private fun lookupExactOrZeroPadded(norm: String): CatalogEntry? {
        exactMap[norm]?.let { return it }
        val dashIdx = norm.indexOf('-')
        if (dashIdx == 3 && norm.length == 6) {
            return exactMap["${norm}0"]
        }
        return null
    }

    private fun sanitizeAlpha(fallbackAlpha: String?, normPlmn: String): String? {
        val candidate = fallbackAlpha?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (candidate.equals("null", ignoreCase = true)) return null
        if (candidate == normPlmn || candidate == normPlmn.replace("-", "")) return null
        if (alphaRules.ignoredMvnoTokens.any { candidate.contains(it, ignoreCase = true) }) return null
        return candidate
    }
}
