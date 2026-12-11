package payout;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

final class PostgresSupport {

	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
		.withDatabaseName("payout")
		.withUsername("payout_admin")
		.withPassword("payout-admin")
		.withInitScript("db/init-role.sql");

	static {
		POSTGRES.start();
	}

	private PostgresSupport() {
	}

	static void register(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", () -> "payout_app");
		registry.add("spring.datasource.password", () -> "payout-app");
		registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
		registry.add("spring.flyway.user", POSTGRES::getUsername);
		registry.add("spring.flyway.password", POSTGRES::getPassword);
		registry.add("app.demo", () -> "false");
	}

	static String databaseUrl(String database) {
		String url = POSTGRES.getJdbcUrl();
		int slash = url.lastIndexOf('/');
		int query = url.indexOf('?', slash);
		String suffix = query < 0 ? "" : url.substring(query);
		return url.substring(0, slash + 1) + database + suffix;
	}

}
