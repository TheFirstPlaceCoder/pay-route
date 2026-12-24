package dev.payroute;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class JsonConfiguration {
	@Bean
	Jackson2ObjectMapperBuilderCustomizer sandboxJson() {
		return builder -> builder.featuresToEnable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION,
				SerializationFeature.WRITE_ENUMS_USING_TO_STRING, DeserializationFeature.READ_ENUMS_USING_TO_STRING,
				DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
				.postConfigurer(mapper -> {
					mapper.coercionConfigFor(LogicalType.Integer)
							.setCoercion(CoercionInputShape.String, CoercionAction.Fail);

					mapper.coercionConfigFor(LogicalType.Boolean)
							.setCoercion(CoercionInputShape.String, CoercionAction.Fail);
				});
	}
}
