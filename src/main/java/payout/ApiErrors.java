package payout;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class ApiErrors {

	private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

	@ExceptionHandler(ApiException.class)
	ResponseEntity<Map<String, Object>> api(ApiException ex) {
		if (ex.status.is5xxServerError()) {
			log.error("payout request failed: {}", ex.code, ex);
		}
		else {
			log.warn("payout request rejected: {}", ex.code);
		}
		return ResponseEntity.status(ex.status).body(Map.of("status", ex.status.value(), "error", ex.code));
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<Map<String, Object>> unexpected(Exception ex) {
		log.error("unexpected payout failure", ex);
		return ResponseEntity.internalServerError().body(Map.of("status", 500, "error", "internal_error"));
	}

}
