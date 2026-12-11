package payout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class ApiAuthFilter extends OncePerRequestFilter {

	private final JdbcClient jdbc;

	private final PasswordEncoder passwords;

	ApiAuthFilter(JdbcClient jdbc, PasswordEncoder passwords) {
		this.jdbc = jdbc;
		this.passwords = passwords;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String path = request.getRequestURI();
		return !(path.startsWith("/payouts") || path.startsWith("/orders/"));
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		Optional<ApiClient> client = authenticate(request.getHeader(HttpHeaders.AUTHORIZATION));
		if (client.isEmpty()) {
			response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
			response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"payout\"");
			response.setContentType("application/json");
			response.getWriter().write("{\"status\":401,\"error\":\"unauthorized\"}");
			return;
		}
		ApiClients.set(client.get());
		try {
			chain.doFilter(request, response);
		}
		finally {
			ApiClients.clear();
		}
	}

	private Optional<ApiClient> authenticate(String header) {
		if (header == null || !header.startsWith("Basic ")) {
			return Optional.empty();
		}
		String decoded;
		try {
			decoded = new String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8);
		}
		catch (IllegalArgumentException ex) {
			return Optional.empty();
		}
		int split = decoded.indexOf(':');
		if (split <= 0) {
			return Optional.empty();
		}
		String username = decoded.substring(0, split);
		String password = decoded.substring(split + 1);
		Optional<Stored> stored = jdbc.sql("""
				select id, username, merchant_id, can_close, password_hash
				from api_clients
				where username = :username
				""")
			.param("username", username)
			.query((rs, n) -> new Stored(
				new ApiClient(rs.getLong("id"), rs.getString("username"), rs.getLong("merchant_id"), rs.getBoolean("can_close")),
				rs.getString("password_hash")))
			.optional();
		if (stored.isEmpty() || !passwords.matches(password, stored.get().hash())) {
			return Optional.empty();
		}
		return Optional.of(stored.get().client());
	}

	private record Stored(ApiClient client, String hash) {
	}

}
