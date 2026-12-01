package io.github.gotousa.shop

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile

/**
 * PostgreSQL with the Django-created schema loaded at container start.
 *
 * The schema file is copied into /docker-entrypoint-initdb.d so the image's own psql runs it
 * unchanged (the dump contains psql meta-commands that a JDBC script runner cannot execute).
 * The image matches the Django project's docker-compose database (postgres:15-alpine).
 */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

	@Bean
	@ServiceConnection
	fun postgresContainer(): PostgreSQLContainer {
		return PostgreSQLContainer(DockerImageName.parse("postgres:15-alpine"))
			.withCopyFileToContainer(
				MountableFile.forClasspathResource("db/legacy-schema.sql"),
				"/docker-entrypoint-initdb.d/01-legacy-schema.sql",
			)
	}

}
