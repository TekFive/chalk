package org.tekfive.chalk.scenarios

import com.zaxxer.hikari.HikariConfig
import org.tekfive.ack.Ack
import org.tekfive.keep.db.DatabaseHandle
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.DriverManager
import java.util.UUID

/**
 * One PostgreSQL server for the whole test run, started in Docker when the first scenario asks for it and removed
 * when the tests end. Each scenario gets a schema of its own, so no scenario sees what another stored.
 */
object ScenarioDatabase {
    private val image = Ack.string(
        "SCENARIO_POSTGRES_IMAGE",
        "postgres:17",
        description = "The PostgreSQL image the scenario tests start.",
    )

    private val startAttempts = Ack.int(
        "SCENARIO_POSTGRES_START_ATTEMPTS",
        3,
        min = 1,
        description = "How many times the scenario tests try to start the PostgreSQL container.",
    )

    private val server: PostgreSQLContainer by lazy { start() }

    private fun start(): PostgreSQLContainer {
        val container = PostgreSQLContainer(DockerImageName.parse(image()))
        // Docker can fail to publish a new container's port. Each attempt creates a new container on another port.
        container.withStartupAttempts(startAttempts())
        container.start()
        return container
    }

    fun open(): ScenarioSchema {
        val name = "scenario_" + UUID.randomUUID().toString().replace("-", "")
        execute("CREATE SCHEMA $name")
        val config = HikariConfig()
        config.jdbcUrl = server.jdbcUrl
        config.username = server.username
        config.password = server.password
        config.schema = name
        return ScenarioSchema(name, DatabaseHandle.open(config))
    }

    internal fun execute(sql: String) {
        DriverManager.getConnection(server.jdbcUrl, server.username, server.password).use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }
}

/** The schema of one scenario and the connections that use it. Closing it drops everything the scenario stored. */
class ScenarioSchema(
    val name: String,
    val handle: DatabaseHandle,
) : AutoCloseable {
    override fun close() {
        handle.close()
        ScenarioDatabase.execute("DROP SCHEMA IF EXISTS $name CASCADE")
    }
}
