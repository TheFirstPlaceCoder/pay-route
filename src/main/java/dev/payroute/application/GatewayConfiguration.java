package dev.payroute.application;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ExecutorService;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import dev.payroute.provider.HttpPaymentProvider;
import dev.payroute.provider.PaymentProvider;
import dev.payroute.provider.ProviderProtocol;

/** Wires the gateway runtime and its managed transport resources */
@Configuration(proxyBeanMethods = false)
@Profile("!simulator")
@EnableScheduling
@EnableConfigurationProperties(GatewaySettings.class)
class GatewayConfiguration {
	@Bean
	Clock clock() {
		return Clock.systemUTC();
	}

	@Bean
	ThreadPoolTaskScheduler taskScheduler(ThreadPoolTaskSchedulerBuilder builder) {
		return builder.threadNamePrefix("payroute-scheduler-").build();
	}

	@Bean(destroyMethod = "close")
	ScheduledExecutorService providerDeadlines() {
		var executor = new ScheduledThreadPoolExecutor(1,
				Thread.ofPlatform().daemon().name("provider-deadline-", 0).factory());
		executor.setRemoveOnCancelPolicy(true);
		executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);

		return executor;
	}

	@Bean(destroyMethod = "close")
	CloseableHttpClient providerClient(GatewaySettings settings) {
		var timeout = Timeout.ofMilliseconds(settings.httpTimeoutMs());
		var pools = PoolingHttpClientConnectionManagerBuilder.create()
				.setMaxConnTotal(24).setMaxConnPerRoute(12)
				.setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(timeout).setSocketTimeout(timeout).build())
				.build();

		return HttpClients.custom().setConnectionManager(pools)
				.setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(timeout).setResponseTimeout(timeout).build())
				.disableAutomaticRetries().disableRedirectHandling().disableContentCompression()
				.evictExpiredConnections().evictIdleConnections(TimeValue.ofSeconds(20)).build();
	}

	@Bean
	ProviderRegistry providerRegistry(GatewaySettings settings, Clock clock, CloseableHttpClient client,
			ObjectMapper json, ScheduledExecutorService providerDeadlines, MeterRegistry metrics) {
		List<PaymentProvider> adapters = List.of(
				new HttpPaymentProvider(ProviderProtocol.NORTH, settings.northUrl(), settings.northSecret(), clock, client,
						json, providerDeadlines, settings.httpTimeoutMs(), new PaymentProvider.Capabilities(true, settings.northLookupEnabled())),
				new HttpPaymentProvider(ProviderProtocol.RIVER, settings.riverUrl(), settings.riverSecret(), clock, client,
						json, providerDeadlines, settings.httpTimeoutMs(), new PaymentProvider.Capabilities(true, true)));

		return new ProviderRegistry(adapters, metrics);
	}

	@Bean(destroyMethod = "close")
	ExecutorService paymentWorkers() {
		return Executors.newFixedThreadPool(8, Thread.ofPlatform().name("payment-worker-", 0).factory());
	}
}
