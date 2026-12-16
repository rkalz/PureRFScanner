package com.example.purerfscanner.model

/**
 * 5-phase unified Shizuku RIL sweep schedule shared across the privileged service,
 * Binder controller, and UI progress bar.
 */
enum class RilPhase(
    val number: Int,
    val barLabel: String,
    val title: String,
    val supportedRats: Set<RatType>
) {
    NTN(1, "1 · NTN", "NTN Satellite", setOf(RatType.LTE, RatType.NR)),
    NR_SUB3(2, "2 · 5G Sub3", "5G NR Sub-3 GHz", setOf(RatType.NR)),
    NR_CBAND(3, "3 · 5G C-Bnd", "5G NR C-Band & CBRS", setOf(RatType.NR)),
    LTE_CORE(4, "4 · LTE", "Core US LTE", setOf(RatType.LTE)),
    LAA_MMWAVE(5, "5 · LAA/mmW", "LTE-LAA & mmWave", setOf(RatType.LTE, RatType.NR));

    fun isEnabledFor(allowedRats: Set<RatType>): Boolean =
        supportedRats.any { it in allowedRats }

    companion object {
        val TOTAL_COUNT: Int = entries.size

        fun fromNumber(number: Int): RilPhase =
            entries.firstOrNull { it.number == number } ?: NTN
    }
}
