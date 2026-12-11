package payout;

import org.springframework.http.HttpStatus;

final class ApiClients {

	private static final ThreadLocal<ApiClient> CURRENT = new ThreadLocal<>();

	private ApiClients() {
	}

	static ApiClient current() {
		ApiClient client = CURRENT.get();
		if (client == null) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized");
		}
		return client;
	}

	static void set(ApiClient client) {
		CURRENT.set(client);
	}

	static void clear() {
		CURRENT.remove();
	}

}
