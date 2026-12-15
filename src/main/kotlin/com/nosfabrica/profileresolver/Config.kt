package com.nosfabrica.profileresolver

/** Everything the job reads from the environment. Names match the GrapeRank worker's. */
data class Config(
    val neo4jUrl: String,
    val neo4jUsername: String,
    val neo4jPassword: String,
    val redisHost: String,
    val redisPort: Int,
    /** Our search relay: it mirrors every kind-0 and verifies what it stores. */
    val searchRelayUrl: String = "wss://search.brainstorm.world",
    val mode: Mode = Mode.INCREMENTAL,
    /** At most one request per domain per this many milliseconds. */
    val perDomainIntervalMs: Long = 500,
    /** At most this many outbound lookups in flight across all domains. */
    val maxConcurrentLookups: Int = 16,
    /** Pages of 500 looked up at once, so one slow domain doesn't hold up the pages after it. */
    val pagesInFlight: Int = 4,
    /** A full pass this often picks up users new to the graph; 0 turns it off. */
    val fullPassEveryDays: Long = 7,
    /** Where zap signers new to the graph get their User id. */
    val scorecardDb: ScorecardDb,
) {
    data class ScorecardDb(
        val host: String,
        val port: Int,
        val name: String,
        val user: String,
        val password: String,
    ) {
        val jdbcUrl get() = "jdbc:postgresql://$host:$port/$name"
    }

    enum class Mode {
        /** Profiles changed since the last run's cursor; the first run, and one a week, is FULL. */
        INCREMENTAL,

        /** Every graph user's profile, read by author. */
        FULL,
    }

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun required(name: String) = env[name]?.takeIf { it.isNotBlank() } ?: error("$name is not set")
            return Config(
                neo4jUrl = required("NEO4J_URL"),
                neo4jUsername = required("NEO4J_USERNAME"),
                neo4jPassword = required("NEO4J_PASSWORD"),
                redisHost = required("REDIS_HOST"),
                redisPort = required("REDIS_PORT").toInt(),
                searchRelayUrl = env["SEARCH_RELAY_URL"]?.takeIf { it.isNotBlank() } ?: "wss://search.brainstorm.world",
                mode = env["RESOLVER_MODE"]?.takeIf { it.isNotBlank() }?.let { Mode.valueOf(it.uppercase()) } ?: Mode.INCREMENTAL,
                perDomainIntervalMs = env["PER_DOMAIN_INTERVAL_MS"]?.toLong() ?: 500,
                maxConcurrentLookups = env["MAX_CONCURRENT_LOOKUPS"]?.toInt() ?: 16,
                pagesInFlight = env["PAGES_IN_FLIGHT"]?.toInt() ?: 4,
                fullPassEveryDays = env["FULL_PASS_EVERY_DAYS"]?.toLong() ?: 7,
                // Without the connection the job refuses to start: it would write nodes with no id.
                scorecardDb =
                    ScorecardDb(
                        host = required("SCORECARD_DB_HOST"),
                        port = required("SCORECARD_DB_PORT").toInt(),
                        name = required("SCORECARD_DB_NAME"),
                        user = required("SCORECARD_DB_USER"),
                        password = required("SCORECARD_DB_PASSWORD"),
                    ),
            )
        }
    }
}
