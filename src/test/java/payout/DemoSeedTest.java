package payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class DemoSeedTest {

	@BeforeAll
	static void databases() throws Exception {
		try (Connection connection = admin("payout"); Statement statement = connection.createStatement()) {
			connection.setAutoCommit(true);
			for (String name : List.of("payout_ordinary", "payout_demo", "payout_upgrade")) {
				boolean exists;
				try (ResultSet existing = statement.executeQuery("select 1 from pg_database where datname = '" + name + "'")) {
					exists = existing.next();
				}
				if (!exists) {
					statement.execute("create database " + name);
				}
			}
		}
	}

	@Test
	void cleanOrdinaryDatabaseHasNoHarborGoods() throws Exception {
		Flyway flyway = flyway("payout_ordinary");
		new DemoSeedPolicy(false).migrate(flyway);
		flyway.validate();
		assertThat(count(flyway, "select count(*) from merchants where name = 'Harbor Goods'")).isZero();
		assertThat(version(flyway)).isEqualTo("12");
	}

	@Test
	void loaderCanInsertSourceRowsAndCannotPostAPayout() throws Exception {
		Flyway flyway = flyway("payout_ordinary");
		new DemoSeedPolicy(false).migrate(flyway);
		assertThat(count(flyway, "select count(*) from pg_roles where rolname = 'payout_loader'")).isEqualTo(1L);
		try (Connection connection = DriverManager.getConnection(PostgresSupport.databaseUrl("payout_ordinary"),
				"payout_loader", "payout-loader")) {
			connection.setAutoCommit(true);
			try (Statement statement = connection.createStatement()) {
				statement.execute("insert into merchants (name) values ('Loaded')");
				SQLException payout = assertThrows(SQLException.class, () -> statement.execute("""
						insert into payouts (merchant_id, period_start, period_end)
						values (1, date '2026-01-01', date '2026-02-01')
						"""));
				assertThat(payout.getSQLState()).isEqualTo("42501");
				SQLException table = assertThrows(SQLException.class,
						() -> statement.execute("create table loader_probe (id int)"));
				assertThat(table.getSQLState()).isEqualTo("42501");
			}
		}
	}

	@Test
	void cleanDemoDatabaseKeepsTheDocumentedSeller() throws Exception {
		Flyway flyway = flyway("payout_demo");
		new DemoSeedPolicy(true).migrate(flyway);
		assertThat(count(flyway, "select count(*) from merchants where name = 'Harbor Goods'")).isEqualTo(1L);
		try (Connection connection = DriverManager.getConnection(PostgresSupport.databaseUrl("payout_demo"), "payout_admin",
				"payout-admin")) {
			JdbcClient jdbc = JdbcClient.create(new SingleConnectionDataSource(connection, true));
			new DemoAccounts(true, jdbc, new BCryptPasswordEncoder()).run(null);
			assertThat(count(flyway, "select count(*) from api_clients where username = 'harbor' and can_close")).isEqualTo(1L);
			assertThat(count(flyway, "select count(*) from api_clients where username = 'harbor-reader' and not can_close"))
				.isEqualTo(1L);
		}
	}

	@Test
	void upgradeFromSeededSchemaKeepsExistingRows() throws Exception {
		Flyway baseline = Flyway.configure()
			.dataSource(PostgresSupport.databaseUrl("payout_upgrade"), "payout_admin", "payout-admin")
			.locations("classpath:db/migration")
			.target("2")
			.load();
		baseline.migrate();
		try (Connection connection = admin("payout_upgrade"); Statement statement = connection.createStatement()) {
			connection.setAutoCommit(true);
			statement.execute("insert into merchants (name) values ('Not Demo')");
			statement.execute("""
					insert into orders (merchant_id, amount, fee, ordered_at)
					select id, 12.34, 0.10, date '2024-05-05' from merchants where name = 'Not Demo'
					""");
		}
		Flyway flyway = flyway("payout_upgrade");
		new DemoSeedPolicy(false).migrate(flyway);
		flyway.validate();
		assertThat(count(flyway, "select count(*) from merchants where name = 'Harbor Goods'")).isEqualTo(1L);
		assertThat(count(flyway, "select count(*) from merchants where name = 'Not Demo'")).isEqualTo(1L);
		assertThat(sum(flyway, """
				select amount from orders o join merchants m on m.id = o.merchant_id where m.name = 'Not Demo'
				""")).isEqualByComparingTo("12.34");
		assertThat(version(flyway)).isEqualTo("12");
	}

	@Test
	void twoOrdinaryStartsRecordTheSeedOnce() throws Exception {
		String database = "payout_race_" + System.nanoTime();
		try (Connection connection = admin("payout"); Statement statement = connection.createStatement()) {
			connection.setAutoCommit(true);
			statement.execute("create database " + database);
		}
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Future<?> first = pool.submit(() -> new DemoSeedPolicy(false).migrate(flyway(database)));
			Future<?> second = pool.submit(() -> new DemoSeedPolicy(false).migrate(flyway(database)));
			first.get();
			second.get();
		}
		finally {
			pool.shutdownNow();
		}
		Flyway flyway = flyway(database);
		flyway.validate();
		assertThat(count(flyway, "select count(*) from flyway_schema_history where version = '2' and success")).isEqualTo(1L);
		assertThat(count(flyway, "select count(*) from merchants where name = 'Harbor Goods'")).isZero();
		assertThat(version(flyway)).isEqualTo("12");
	}

	@Test
	void apostropheInTheRolePasswordStaysInsideTheLiteral() throws Exception {
		String script = Files.readString(Path.of("docker/init-app-role.sh"));
		assertThat(script).contains("%L").doesNotContain("${PAYOUT_APP_PASSWORD}");
		String password = "o'reilly";
		try (Connection connection = admin("payout")) {
			connection.setAutoCommit(true);
			String create;
			try (PreparedStatement format = connection.prepareStatement(
					"select format('create role payout_quote_probe login password %L', ?)")) {
				format.setString(1, password);
				try (ResultSet rows = format.executeQuery()) {
					rows.next();
					create = rows.getString(1);
				}
			}
			try (Statement statement = connection.createStatement()) {
				statement.execute("drop role if exists payout_quote_probe");
				statement.execute(create);
			}
		}
		try (Connection login = DriverManager.getConnection(PostgresSupport.POSTGRES.getJdbcUrl(), "payout_quote_probe",
				password)) {
			assertThat(login.isValid(2)).isTrue();
		}
		try (Connection connection = admin("payout"); Statement statement = connection.createStatement()) {
			connection.setAutoCommit(true);
			statement.execute("drop role if exists payout_quote_probe");
		}
	}

	@Test
	void apiContainerDoesNotReceiveTheMigrationPassword() throws Exception {
		String compose = Files.readString(Path.of("docker-compose.yml"));
		int app = compose.indexOf("\n  app:");
		assertThat(app).isPositive();
		String appBlock = compose.substring(app);
		assertThat(appBlock).doesNotContain("PAYOUT_FLYWAY_PASSWORD")
			.doesNotContain("PAYOUT_FLYWAY_USER")
			.doesNotContain("payout_admin");
		assertThat(appBlock).contains("PAYOUT_FLYWAY_ENABLED: \"false\"");
		assertThat(compose).contains("migrate:").contains("service_completed_successfully");
	}

	private static Flyway flyway(String database) {
		return Flyway.configure()
			.dataSource(PostgresSupport.databaseUrl(database), "payout_admin", "payout-admin")
			.locations("classpath:db/migration")
			.load();
	}

	private static Connection admin(String database) throws Exception {
		return DriverManager.getConnection(PostgresSupport.databaseUrl(database), "payout_admin", "payout-admin");
	}

	private static long count(Flyway flyway, String sql) throws Exception {
		try (Connection connection = flyway.getConfiguration().getDataSource().getConnection();
				Statement statement = connection.createStatement();
				ResultSet rows = statement.executeQuery(sql)) {
			rows.next();
			return rows.getLong(1);
		}
	}

	private static BigDecimal sum(Flyway flyway, String sql) throws Exception {
		try (Connection connection = flyway.getConfiguration().getDataSource().getConnection();
				Statement statement = connection.createStatement();
				ResultSet rows = statement.executeQuery(sql)) {
			rows.next();
			return rows.getBigDecimal(1);
		}
	}

	private static String version(Flyway flyway) {
		return flyway.info().current().getVersion().getVersion();
	}

}
