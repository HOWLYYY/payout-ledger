package payout;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.validation.BindException;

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

	@ExceptionHandler({
			ServletRequestBindingException.class,
			MethodArgumentTypeMismatchException.class,
			MethodArgumentNotValidException.class,
			BindException.class,
			HttpMessageNotReadableException.class
	})
	ResponseEntity<Map<String, Object>> badRequest(Exception ex) {
		log.warn("rejected malformed payout request: {}", ex.toString());
		return ResponseEntity.badRequest().body(Map.of("status", 400, "error", "bad_request"));
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<Map<String, Object>> unexpected(Exception ex) {
		log.error("unexpected payout failure", ex);
		return ResponseEntity.internalServerError().body(Map.of("status", 500, "error", "internal_error"));
	}

}
