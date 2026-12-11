package payout;

import org.springframework.http.HttpStatus;

class ApiException extends RuntimeException {

	final HttpStatus status;

	final String code;

	ApiException(HttpStatus status, String code) {
		super(code);
		this.status = status;
		this.code = code;
	}

}
