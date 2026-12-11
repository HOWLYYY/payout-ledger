package payout;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.util.Base64;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc
abstract class PayoutSpringTest {

	@Autowired
	MockMvc http;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	Ledger ledger;

	@Autowired
	MutableClock clock;

	@Autowired
	javax.sql.DataSource dataSource;

	@Autowired
	PasswordEncoder passwords;

	@DynamicPropertySource
	static void postgresProperties(DynamicPropertyRegistry registry) {
		PostgresSupport.register(registry);
	}

	@AfterEach
	void resetProbes() {
		clock.reset();
		ledger.setAfterSales(null);
	}

	record Actor(long merchantId, String username) {
	}

	Actor actor(String name, boolean canClose) {
		long merchantId = merchant(name);
		String username = name.toLowerCase().replace(' ', '-') + "-" + merchantId;
		admin().sql("""
				insert into api_clients (username, password_hash, merchant_id, can_close)
				values (:username, :password, :merchant, :canClose)
				""")
			.param("username", username)
			.param("password", passwords.encode("secret"))
			.param("merchant", merchantId)
			.param("canClose", canClose)
			.update();
		return new Actor(merchantId, username);
	}

	Actor reader(Actor owner) {
		String username = "reader-" + owner.merchantId();
		admin().sql("""
				insert into api_clients (username, password_hash, merchant_id, can_close)
				values (:username, :password, :merchant, false)
				""")
			.param("username", username)
			.param("password", passwords.encode("secret"))
			.param("merchant", owner.merchantId())
			.update();
		return new Actor(owner.merchantId(), username);
	}

	ResultActions close(Actor actor, String from, String to) throws Exception {
		return http.perform(post("/payouts")
			.header("Authorization", basic(actor.username()))
			.param("merchantId", Long.toString(actor.merchantId()))
			.param("from", from)
			.param("to", to));
	}

	String closeOk(Actor actor, String from, String to) throws Exception {
		return close(actor, from, to).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
			.andReturn()
			.getResponse()
			.getContentAsString();
	}

	ResultActions trace(Actor actor, long orderId) throws Exception {
		return http.perform(get("/orders/{orderId}/trace", orderId).header("Authorization", basic(actor.username())));
	}

	long merchant(String name) {
		return loader().sql("insert into merchants (name) values (:name) returning id")
			.param("name", name)
			.query(Long.class)
			.single();
	}

	long order(long merchant, String amount, String fee, LocalDate day) {
		return loader().sql("""
				insert into orders (merchant_id, amount, fee, ordered_at)
				values (:merchant, :amount, :fee, :day)
				returning id
				""")
			.param("merchant", merchant)
			.param("amount", new BigDecimal(amount))
			.param("fee", new BigDecimal(fee))
			.param("day", day)
			.query(Long.class)
			.single();
	}

	private volatile boolean loaderReady;

	JdbcClient admin() {
		return JdbcClient.create(new DriverManagerDataSource(PostgresSupport.POSTGRES.getJdbcUrl(), "payout_admin",
				"payout-admin"));
	}

	JdbcClient loader() {
		ensureLoader();
		return JdbcClient.create(new DriverManagerDataSource(PostgresSupport.POSTGRES.getJdbcUrl(), "payout_loader",
				"payout-loader"));
	}

	Connection loaderConnection() throws java.sql.SQLException {
		ensureLoader();
		return java.sql.DriverManager.getConnection(PostgresSupport.POSTGRES.getJdbcUrl(), "payout_loader",
				"payout-loader");
	}

	private void ensureLoader() {
		if (loaderReady) {
			return;
		}
		admin().sql("grant select, insert on merchants, orders, refunds to payout_loader").update();
		admin().sql("grant usage, select on merchants_id_seq, orders_id_seq, refunds_id_seq to payout_loader").update();
		loaderReady = true;
	}

	void orderAndRefundCommitted(long merchant, String amount, String fee, String refund, LocalDate day) {
		try (Connection connection = loaderConnection()) {
			connection.setAutoCommit(false);
			long orderId;
			try (PreparedStatement statement = connection.prepareStatement("""
					insert into orders (merchant_id, amount, fee, ordered_at) values (?, ?, ?, ?) returning id
					""")) {
				statement.setLong(1, merchant);
				statement.setBigDecimal(2, new BigDecimal(amount));
				statement.setBigDecimal(3, new BigDecimal(fee));
				statement.setDate(4, Date.valueOf(day));
				try (java.sql.ResultSet rows = statement.executeQuery()) {
					rows.next();
					orderId = rows.getLong(1);
				}
			}
			try (PreparedStatement statement = connection.prepareStatement("""
					insert into refunds (order_id, amount, refunded_at) values (?, ?, ?)
					""")) {
				statement.setLong(1, orderId);
				statement.setBigDecimal(2, new BigDecimal(refund));
				statement.setDate(3, Date.valueOf(day));
				statement.executeUpdate();
			}
			connection.commit();
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	void orderCommitted(long merchant, String amount, String fee, LocalDate day) {
		try (Connection connection = loaderConnection()) {
			connection.setAutoCommit(true);
			try (PreparedStatement statement = connection.prepareStatement("""
					insert into orders (merchant_id, amount, fee, ordered_at) values (?, ?, ?, ?)
					""")) {
				statement.setLong(1, merchant);
				statement.setBigDecimal(2, new BigDecimal(amount));
				statement.setBigDecimal(3, new BigDecimal(fee));
				statement.setDate(4, Date.valueOf(day));
				statement.executeUpdate();
			}
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	Connection adminConnection() throws java.sql.SQLException {
		return java.sql.DriverManager.getConnection(PostgresSupport.POSTGRES.getJdbcUrl(), "payout_admin", "payout-admin");
	}

	void refund(long order, String amount, LocalDate day) {
		loader().sql("""
				insert into refunds (order_id, amount, refunded_at)
				values (:order, :amount, :day)
				""")
			.param("order", order)
			.param("amount", new BigDecimal(amount))
			.param("day", day)
			.update();
	}

	long count(String sql, long id) {
		return jdbc.sql(sql).param("id", id).query(Long.class).single();
	}

	long payoutCount(long merchantId) {
		return count("select count(*) from payouts where merchant_id = :id", merchantId);
	}

	static String basic(String username) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":secret").getBytes(StandardCharsets.UTF_8));
	}

	static long idOf(String json) {
		return ((Number) com.jayway.jsonpath.JsonPath.read(json, "$.id")).longValue();
	}

	static void assertMoney(String json, String path, String expected) {
		assertThat(new BigDecimal(com.jayway.jsonpath.JsonPath.read(json, path).toString())).isEqualByComparingTo(expected);
	}

}
