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
import org.flywaydb.core.api.FlywayException;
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
			for (String name : List.of("payout_ordinary", "payout_demo", "payout_upgrade", "payout_v11", "payout_v12")) {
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
		assertThat(version(flyway)).isEqualTo("13");
	}

	@Test
	void loaderCanInsertSourceRowsAndCannotPostAPayout() throws Exception {
		String migration = Files.readString(Path.of("src/main/resources/db/migration/V12__loader.sql"));
		assertThat(migration.toLowerCase()).doesNotContain("password");
		Flyway flyway = flyway("payout_ordinary");
		new DemoSeedPolicy(false).migrate(flyway);
		assertThat(count(flyway, "select count(*) from pg_roles where rolname = 'payout_loader'")).isEqualTo(1L);
		assertLoaderWritesSourceRowsOnly("payout_ordinary");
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
		assertThat(version(flyway)).isEqualTo("13");
		assertLoaderWritesSourceRowsOnly("payout_upgrade");
	}

	@Test
	void upgradeFromV11KeepsSourceRowsAndEnablesLoader() throws Exception {
		Flyway baseline = Flyway.configure()
			.dataSource(PostgresSupport.databaseUrl("payout_v11"), "payout_admin", "payout-admin")
			.locations("classpath:db/migration")
			.target("11")
			.load();
		baseline.migrate();
		assertThat(version(baseline)).isEqualTo("11");
		try (Connection connection = admin("payout_v11"); Statement statement = connection.createStatement()) {
			connection.setAutoCommit(true);
			statement.execute("insert into merchants (name) values ('Kept From V11')");
			statement.execute("""
					insert into orders (merchant_id, amount, fee, ordered_at)
					select id, 12.34, 0.10, date '2024-05-05' from merchants where name = 'Kept From V11'
					""");
		}
		Flyway flyway = flyway("payout_v11");
		new DemoSeedPolicy(false).migrate(flyway);
		flyway.validate();
		assertThat(version(flyway)).isEqualTo("13");
		assertThat(count(flyway, "select count(*) from merchants where name = 'Kept From V11'")).isEqualTo(1L);
		assertThat(sum(flyway, """
				select amount from orders o join merchants m on m.id = o.merchant_id where m.name = 'Kept From V11'
				""")).isEqualByComparingTo("12.34");
		assertLoaderWritesSourceRowsOnly("payout_v11");
	}

	@Test
	void upgradeFromV12StopsOnAnEarlyRefundAndCanBeRetried() throws Exception {
		Flyway flyway = flyway("payout_v12");
		Flyway.configure().configuration(flyway.getConfiguration()).target("12").load().migrate();
		try (Connection connection = admin("payout_v12"); Statement statement = connection.createStatement()) {
			statement.execute("update refunds set refunded_at = date '2026-01-11' where id = 1");
			FlywayException failure = assertThrows(FlywayException.class, flyway::migrate);
			assertThat(failure).hasStackTraceContaining("refund 1 predates order 1");
			assertThat(version(flyway)).isEqualTo("12");
			assertThat(statement.executeUpdate("""
					update refunds set refunded_at = date '2026-02-04'
					where id = 1 and refunded_at = date '2026-01-11'
					""")).isOne();
		}
		flyway.migrate();
		flyway.validate();
		assertThat(version(flyway)).isEqualTo("13");
		assertThat(count(flyway, "select count(*) from refunds where id = 1 and refunded_at = date '2026-02-04'")).isOne();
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
		assertThat(version(flyway)).isEqualTo("13");
	}

	@Test
	void apostropheInTheRolePasswordStaysInsideTheLiteral() throws Exception {
		String script = Files.readString(Path.of("docker/init-app-role.sh"));
		assertThat(script).contains("%L").contains("payout_loader").doesNotContain("${PAYOUT_APP_PASSWORD}")
			.doesNotContain("${PAYOUT_LOADER_PASSWORD}");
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
			.doesNotContain("payout_admin")
			.doesNotContain("PAYOUT_LOADER_PASSWORD");
		assertThat(appBlock).contains("PAYOUT_FLYWAY_ENABLED: \"false\"");
		assertThat(compose).contains("migrate:").contains("service_completed_successfully");
	}

	private static void assertLoaderWritesSourceRowsOnly(String database) throws Exception {
		try (Connection connection = DriverManager.getConnection(PostgresSupport.databaseUrl(database), "payout_loader",
				"payout-loader")) {
			connection.setAutoCommit(true);
			try (Statement statement = connection.createStatement()) {
				long merchant;
				try (ResultSet rows = statement.executeQuery("insert into merchants (name) values ('Loaded') returning id")) {
					rows.next();
					merchant = rows.getLong(1);
				}
				long order;
				try (ResultSet rows = statement.executeQuery("""
						insert into orders (merchant_id, amount, fee, ordered_at)
						values (%d, 10.00, 1.00, date '2026-01-04')
						returning id
						""".formatted(merchant))) {
					rows.next();
					order = rows.getLong(1);
				}
				statement.execute("""
						insert into refunds (order_id, amount, refunded_at)
						values (%d, 1.00, date '2026-01-05')
						""".formatted(order));
				assertSqlState("42501", () -> statement.execute("""
						insert into api_clients (username, password_hash, merchant_id, can_close)
						values ('escalation', 'x', %d, true)
						""".formatted(merchant)));
				assertSqlState("42501", () -> statement.execute("""
						insert into payouts (merchant_id, period_start, period_end)
						values (%d, date '2026-01-01', date '2026-02-01')
						""".formatted(merchant)));
				assertSqlState("42501", () -> statement.execute("""
						insert into payout_entries (payout_id, order_id, kind, amount)
						values (1, %d, 'SALE', 10.00)
						""".formatted(order)));
			}
		}
	}

	private static void assertSqlState(String expected, ThrowingSql action) {
		SQLException error = assertThrows(SQLException.class, action::run);
		assertThat(error.getSQLState()).isEqualTo(expected);
	}

	@FunctionalInterface
	private interface ThrowingSql {
		void run() throws SQLException;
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
