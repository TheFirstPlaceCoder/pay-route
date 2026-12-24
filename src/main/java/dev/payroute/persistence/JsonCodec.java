package dev.payroute.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Serializes application-owned JSON records stored in PostgreSQL */
@Component
@Profile("!simulator")
public class JsonCodec {
	private final ObjectMapper mapper;

	JsonCodec(ObjectMapper mapper) {
		this.mapper = mapper;
	}

	/**
	 * Encodes an application-owned value
	 *
	 * @param value value to store
	 * @return JSON
	 */
	public String write(Object value) {
		try {
			return mapper.writeValueAsString(value);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException("Cannot encode stored value", ex);
		}
	}

	/**
	 * Reads an application-owned value
	 *
	 * @param <T> value type
	 * @param value stored JSON
	 * @param type expected type
	 * @return value
	 */
	public <T> T read(String value, TypeReference<T> type) {
		try {
			return mapper.readValue(value, type);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException("Cannot decode stored value", ex);
		}
	}
}
