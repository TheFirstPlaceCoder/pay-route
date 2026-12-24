package dev.payroute.http;

import java.net.URI;
import java.util.Locale;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import dev.payroute.application.Rejected;
import dev.payroute.provider.Signatures.InvalidAuthentication;

/** Maps classified failures and MVC errors to Problem Details */
@RestControllerAdvice
@Profile("!simulator")
class Problems extends ResponseEntityExceptionHandler {
	@ExceptionHandler(Rejected.class)
	ResponseEntity<ProblemDetail> rejected(Rejected ex) {
		HttpStatus status = switch (ex.kind()) {
			case INVALID -> HttpStatus.BAD_REQUEST;
			case CONFLICT -> HttpStatus.CONFLICT;
			case NOT_FOUND -> HttpStatus.NOT_FOUND;
			case NOT_ELIGIBLE -> HttpStatus.UNPROCESSABLE_ENTITY;
			case UNAUTHENTICATED -> HttpStatus.UNAUTHORIZED;
			case CONTENT_TOO_LARGE -> HttpStatus.PAYLOAD_TOO_LARGE;
			case DEPENDENCY -> HttpStatus.SERVICE_UNAVAILABLE;
		};
		var body = problem(status, ex.kind().name().toLowerCase(Locale.ROOT), ex.getMessage());
		var response = ResponseEntity.status(status);

		if (status == HttpStatus.UNAUTHORIZED) {
			response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
		}

		return response.body(body);
	}

	@ExceptionHandler(InvalidAuthentication.class)
	ProblemDetail signature() {
		return problem(HttpStatus.UNAUTHORIZED, "invalid_webhook_authentication", "Invalid webhook authentication");
	}

	@ExceptionHandler(IllegalArgumentException.class)
	ProblemDetail invalid(IllegalArgumentException ex) {
		return problem(HttpStatus.BAD_REQUEST, "invalid", ex.getMessage());
	}

	private static ProblemDetail problem(HttpStatus status, String code, String detail) {
		var body = ProblemDetail.forStatusAndDetail(status, detail);
		body.setType(URI.create("urn:payroute:problem:" + code));
		body.setProperty("code", code);
		return body;
	}
}
