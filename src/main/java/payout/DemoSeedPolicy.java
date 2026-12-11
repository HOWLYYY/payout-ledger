package payout;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.stereotype.Component;

@Component
class DemoSeedPolicy implements FlywayMigrationStrategy {

	private static final Logger log = LoggerFactory.getLogger(DemoSeedPolicy.class);

	private final boolean demo;

	DemoSeedPolicy(@Value("${app.demo:false}") boolean demo) {
		this.demo = demo;
	}

	@Override
	public void migrate(Flyway flyway) {
		MigrationInfo seed = Arrays.stream(flyway.info().all())
			.filter(info -> info.getVersion() != null && "2".equals(info.getVersion().getVersion()))
			.findFirst()
			.orElseThrow(() -> new IllegalStateException("V2 seed migration is missing from the classpath"));
		if (demo || seed.getState() == MigrationState.SUCCESS) {
			flyway.migrate();
			return;
		}
		Flyway.configure().configuration(flyway.getConfiguration()).target("1").load().migrate();
		recordAppliedSeed(flyway.getConfiguration().getDataSource(), seed);
		log.info("Recorded V2 seed as applied without executing it. No existing rows were deleted.");
		flyway.migrate();
	}

	private static void recordAppliedSeed(DataSource dataSource, MigrationInfo seed) {
		try (Connection connection = dataSource.getConnection();
				PreparedStatement insert = connection.prepareStatement("""
						insert into flyway_schema_history
							(installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)
						values (
							(select coalesce(max(installed_rank), 0) + 1 from flyway_schema_history),
							'2', ?, ?, ?, ?, current_user, 0, true)
						""")) {
			if (seed.getChecksum() == null) {
				throw new IllegalStateException("V2 seed has no checksum");
			}
			insert.setString(1, seed.getDescription());
			insert.setString(2, seed.getType().name());
			insert.setString(3, seed.getScript());
			insert.setInt(4, seed.getChecksum());
			insert.executeUpdate();
			try (PreparedStatement check = connection.prepareStatement(
					"select version, checksum, success from flyway_schema_history where version = '2'");
					ResultSet rows = check.executeQuery()) {
				if (!rows.next() || !rows.getBoolean("success")) {
					throw new IllegalStateException("V2 seed was not recorded in flyway_schema_history");
				}
			}
		}
		catch (Exception ex) {
			throw new IllegalStateException("could not record the unexecuted V2 seed", ex);
		}
	}

}
