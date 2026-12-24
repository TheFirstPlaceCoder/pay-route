package dev.payroute;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Starts the sandbox gateway or a simulator, depending on the active profile */
@SpringBootApplication
public class PayRoute {
	/**
	 * Starts the configured process
	 *
	 * @param args Spring Boot command-line arguments
	 */
	public static void main(String[] args) {
		SpringApplication.run(PayRoute.class, args);
	}
}
