package test.dns.client;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Values are defined under service-x in application.yaml. */
@ConfigurationProperties("service-x")
public record ServiceXProperties(String baseUrl, Duration connectTimeout, Duration responseTimeout, Dns dns, Pool pool) {

	public record Dns(Duration queryTimeout, Duration maxWait, Duration retryInterval, Duration maxStale) {
	}

	public record Pool(int maxConnections, Duration pendingAcquireTimeout, Duration maxIdleTime, Duration maxLifeTime,
			int maxLifeTimeVariance, Duration evictInterval) {
	}

}
