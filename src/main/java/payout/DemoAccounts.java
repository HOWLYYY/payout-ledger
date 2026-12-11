package payout;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnProperty(name = "app.migrate-only", havingValue = "true")
class DemoAccounts implements ApplicationRunner {

	private final boolean demo;

	private final JdbcClient jdbc;

	private final PasswordEncoder passwords;

	DemoAccounts(@Value("${app.demo:false}") boolean demo, JdbcClient jdbc, PasswordEncoder passwords) {
		this.demo = demo;
		this.jdbc = jdbc;
		this.passwords = passwords;
	}

	@Override
	public void run(ApplicationArguments args) {
		if (!demo) {
			return;
		}
		Long merchant = jdbc.sql("select id from merchants where name = 'Harbor Goods'")
			.query(Long.class)
			.optional()
			.orElse(null);
		if (merchant == null) {
			throw new IllegalStateException("demo mode did not find Harbor Goods; the seed was not applied");
		}
		ensure("harbor", "harbor-demo", merchant, true);
		ensure("harbor-reader", "reader-demo", merchant, false);
	}

	private void ensure(String username, String password, long merchantId, boolean canClose) {
		if (jdbc.sql("select id from api_clients where username = :username")
			.param("username", username)
			.query(Long.class)
			.optional()
			.isPresent()) {
			return;
		}
		jdbc.sql("""
				insert into api_clients (username, password_hash, merchant_id, can_close)
				values (:username, :password, :merchant, :canClose)
				""")
			.param("username", username)
			.param("password", passwords.encode(password))
			.param("merchant", merchantId)
			.param("canClose", canClose)
			.update();
	}

}
