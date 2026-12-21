@file:Suppress("MagicNumber")

package com.openminis.app.data.db

/**
 * [P-33 / ZC-PP-025] Immutable checksum ledger for historical Room migrations.
 *
 * Every migration's executed SQL statements are normalized (trim + collapse
 * whitespace) and hashed with SHA-256. The ledger lives in code so an accidental
 * edit of an already-shipped migration (whose checksum is recorded here) makes
 * `MigrationLedgerTest` fail: historical migrations are immutable, new schema
 * changes must be a new migration + new ledger entry.
 */
object MigrationLedger {

    const val APP_DATABASE = "AppDatabase"
    const val PROVIDER_DATABASE = "ProviderDatabase"

    data class Entry(
        val database: String,
        val fromVersion: Int,
        val toVersion: Int,
        val sha256: String,
    )

    data class Verification(val mismatches: List<String>) {
        val ok: Boolean get() = mismatches.isEmpty()
    }

    // Filled by the migration checksum generator; each entry is pinned to the
    // immutable SQL of one adjacent migration.
    private val APP_ENTRIES: List<Entry> = listOf(
        Entry(APP_DATABASE, 1, 2, "3faeea655ab57442862010a5efd78629503799c5ce146226b48d94ed631bfe35"),
        Entry(APP_DATABASE, 2, 3, "44fe3678086fa1417fac8590dbfb37a35c29e2b2d0f5f815f9b55bdc71705e49"),
        Entry(APP_DATABASE, 3, 4, "2d6e651194105f739e7dfe826f16e749c2efee617888d13fd5a266d07029401f"),
        Entry(APP_DATABASE, 4, 5, "c6d5ee46ee51f2a66499128c83d20ecf5f7906b9c616738e6a77ca19adc61034"),
        Entry(APP_DATABASE, 5, 6, "050d160720612d690a172765f0b3c8d237a2a661bd525101ba4784321c15535a"),
        Entry(APP_DATABASE, 6, 7, "af3bf9713b489fabc659990f11a6afca03c83f111e5edbc4fcbfcfd8d0a7f137"),
        Entry(APP_DATABASE, 7, 8, "0079aee3eaaf643c8a1cc25228664c564bde1101948d5e4150b2cecc44d9590f"),
        Entry(APP_DATABASE, 8, 9, "c6ec1ba21b0eb5c9407a09f1131a3e5a4e5454f8e8fadb623269ef320b468023"),
        Entry(APP_DATABASE, 9, 10, "84d0758207988d240c1dc832e6a47b3d0e0bab641b8f91c997c29cea2bf1ec14"),
        Entry(APP_DATABASE, 10, 11, "91e0d554548c711ff704db7a99fe3e95f1ff25862742b572fa2ca3ee948a5e62"),
        Entry(APP_DATABASE, 11, 12, "97f9f6e74fd911171072578e5ddd6c92d0b88b8e6a2cb3246c1ae87686f447e8"),
        Entry(APP_DATABASE, 12, 13, "a93099fd3b4e5dafdba55d925168488e9859d26beed11b0d37994ded967f7a85"),
        Entry(APP_DATABASE, 13, 14, "25d9fc1210b3823c68cefa137db9c2fad1a4e6e0aa986d5efd2c0c257c33f9ca"),
        Entry(APP_DATABASE, 14, 15, "a78ab6cf422f9ad57f5a50140ee49e2717c00d825933afea55526396e68f29f5"),
        Entry(APP_DATABASE, 15, 16, "f2b3115ee732b567450777419b192895d235b84430fafa346a6078dcff8e7353"),
        Entry(APP_DATABASE, 16, 17, "905db147a13f7b84af5008060a03c4ab3ca7349c81a14fdd8615843353475a84"),
        Entry(APP_DATABASE, 17, 18, "6277c6b5798f25233c925b9d26295725db9368b6fc58b102d771764f5da8bcd2"),
        Entry(APP_DATABASE, 18, 19, "9704d291adf4c90340af20d6dbce5d1c594f90353864f8cbb20c6e5a148451e7"),
    )

    private val PROVIDER_ENTRIES: List<Entry> = listOf(
        Entry(PROVIDER_DATABASE, 1, 2, "5a95131ef04c8080e33ec5a280e71e63108af27f2f783808062b841ac74a60c5"),
        Entry(PROVIDER_DATABASE, 2, 3, "dfd81b1e96a41ae81b735789b1c1b04cf56597eaf6153ef244d274c33e47c6ad"),
        Entry(PROVIDER_DATABASE, 3, 4, "95bb8e90b8e4b85ff8ba9071a558d50e5bac49fbc4f62e1e1210290688a4bbaf"),
        Entry(PROVIDER_DATABASE, 4, 5, "1f85202d9df59fab6e4fba96cbff34a3770a3a7717e88dc31d6e13c354b5b25c"),
        Entry(PROVIDER_DATABASE, 5, 6, "a5b77b73ec67bf43b5cd742d1b16069993d5af836cc13a62a4132ab6e659c6f3"),
        Entry(PROVIDER_DATABASE, 6, 7, "7ef5e7ae9b3332b925bfe8e66e97352b0735faef593995f5f6945460acf1408d"),
    )

    fun entries(database: String): List<Entry> = when (database) {
        APP_DATABASE -> APP_ENTRIES
        PROVIDER_DATABASE -> PROVIDER_ENTRIES
        else -> emptyList()
    }

    fun normalize(sql: String): String = sql.trim().replace(Regex("\\s+"), " ")

    fun digest(statements: List<String>): String =
        StorageChecksum.sha256(statements.joinToString("\n") { normalize(it) })

    /**
     * Compare the checksums of actually executed migration statements against
     * the immutable ledger. [actual] is keyed by the migration's start version.
     */
    fun verify(database: String, actual: Map<Int, List<String>>): Verification {
        val expected = entries(database)
        val mismatches = ArrayList<String>()
        if (expected.isEmpty()) {
            mismatches.add("$database: unknown database (no ledger entries)")
            return Verification(mismatches)
        }
        val expectedByFrom = expected.associateBy { it.fromVersion }
        for (entry in expected) {
            val statements = actual[entry.fromVersion]
            if (statements == null) {
                mismatches.add(
                    "${entry.database} ${entry.fromVersion}->${entry.toVersion}: missing migration",
                )
                continue
            }
            val actualDigest = digest(statements)
            if (actualDigest != entry.sha256) {
                mismatches.add(
                    "${entry.database} ${entry.fromVersion}->${entry.toVersion}: " +
                        "checksum mismatch (expected ${entry.sha256}, got $actualDigest)",
                )
            }
        }
        for (from in actual.keys.sorted()) {
            if (!expectedByFrom.containsKey(from)) {
                mismatches.add("$database: unexpected migration from v$from")
            }
        }
        return Verification(mismatches)
    }
}
