package test.dns.client;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.resolver.dns.DnsServerAddressStreamProvider;
import io.netty.resolver.dns.SingletonDnsServerAddressStreamProvider;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.client.WebClient;
import test.dns.simulation.FakeDnsServer;
import test.dns.simulation.FakeDnsServer.Mode;
import test.dns.simulation.FakeServiceX;
import test.dns.simulation.FakeServiceX.Server;

/** Tests the actual serviceXWebClient bean (connection pool + resolver) with shorter durations. */
@SpringBootTest(properties = { "service-x.dns.query-timeout=300ms", "service-x.dns.max-wait=500ms",
		"service-x.pool.max-life-time=3s", "service-x.pool.max-life-time-variance=0" })
@DisplayName("WebClient: connection pool combined with the stale DNS cache")
class ServiceXWebClientTest {

	private static final FakeDnsServer dns = new FakeDnsServer(1);

	private static final FakeServiceX serviceX = new FakeServiceX(0);

	@Autowired
	@Qualifier("serviceXWebClient")
	private WebClient client;

	@BeforeEach
	void resetDns() {
		dns.mode(Mode.HEALTHY);
		dns.pointTo(Server.A);
	}

	@AfterAll
	static void close() {
		dns.close();
		serviceX.close();
	}

	@Test
	@DisplayName("Open connections are not affected when DNS is down")
	void openConnectionIsNotAffectedWhenDnsIsDown() throws Exception {
		String host = "open-connection.test";
		assertThat(call(host)).isEqualTo("A");

		dns.mode(Mode.DOWN);
		Thread.sleep(1500); // the TTL has expired, but the connection lifetime has not
		assertThat(call(host)).isEqualTo("A");
		assertThat(dns.queries(host)).isEqualTo(1);
	}

	@Test
	@DisplayName("Follows a GSLB change after max-life-time")
	void followsGslbChangeAfterMaxLifeTime() throws Exception {
		String host = "gslb-change.test";
		assertThat(call(host)).isEqualTo("A");

		dns.pointTo(Server.B);
		Thread.sleep(1500);
		assertThat(call(host)).isEqualTo("A"); // the existing connection is still in use
		Thread.sleep(2000);
		assertThat(call(host)).isEqualTo("B");
	}

	@Test
	@DisplayName("Reconnects with the last known IP when the connection expires while DNS is down")
	void reconnectsWithLastKnownIpWhenDnsIsDown() throws Exception {
		String host = "expired-connection.test";
		assertThat(call(host)).isEqualTo("A");

		dns.mode(Mode.DOWN);
		Thread.sleep(3500);
		assertThat(call(host)).isEqualTo("A");
		assertThat(dns.queries(host)).isGreaterThan(1); // DNS was queried but did not answer
	}

	private String call(String host) {
		return client.get()
			.uri("http://" + host + ":" + serviceX.port())
			.retrieve()
			.bodyToMono(String.class)
			.block(Duration.ofSeconds(10));
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class FakeDnsConfig {

		@Bean
		DnsServerAddressStreamProvider fakeDnsServers() {
			return new SingletonDnsServerAddressStreamProvider(dns.address());
		}

	}

}
