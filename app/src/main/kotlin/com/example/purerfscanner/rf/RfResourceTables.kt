package com.example.purerfscanner.rf

import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin classpath TSV loader for static RF reference tables (`src/main/resources/rf/`).
 * Works identically inside Android APK (`PathClassLoader`), Shizuku `app_process`, and JVM unit tests.
 */
internal object RfResourceTables {

    fun readTsv(resourcePath: String, expectedMinCols: Int): List<List<String>> {
        val stream = RfResourceTables::class.java.classLoader?.getResourceAsStream(resourcePath)
            ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(resourcePath)
            ?: error("Missing packaged RF resource: $resourcePath")

        return stream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
            lines
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { line ->
                    val cols = line.split('\t').map { it.trim() }
                    require(cols.size >= expectedMinCols) {
                        "Malformed row in $resourcePath (expected >= $expectedMinCols cols, got ${cols.size}): $line"
                    }
                    cols
                }
                .toList()
        }
    }

    fun String.nullIfDash(): String? = takeIf { it.isNotEmpty() && it != "-" }
}
