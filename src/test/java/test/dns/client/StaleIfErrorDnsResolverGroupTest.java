package test.dns.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.netty.resolver.ResolvedAddressTypes;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.SequentialDnsServerAddressStreamProvider;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import test.dns.simulation.FakeDnsServer;
import test.dns.simulation.FakeDnsServer.Mode;
import test.dns.simulation.FakeServiceX;
import test.dns.simulation.FakeServiceX.Server;

/** The clients in this test have no connection pool, so every request goes through the resolver. */
@DisplayName("Resolver: uses the last known IP when DNS fails")
class StaleIfErrorDnsResolverGroupTest {

	private static final String HOST = "service-x.test";

	private static final Duration QUERY_TIMEOUT = Duration.ofMillis(800);

	private static final Duration MAX_WAIT = Duration.ofMillis(500);

	private static final Duration RETRY_INTERVAL = Duration.ofSeconds(2);

	private static final Duration MAX_STALE = Duration.ofMinutes(1);

	private static final int TTL_SECONDS = 1;

	private final FakeDnsServer dns = new FakeDnsServer(TTL_SECONDS);

	private final FakeServiceX serviceX = new FakeServiceX(0);

	@AfterEach
	void close() {
		dns.close();
		serviceX.close();
	}

	@Test
	@DisplayName("Baseline: the default Netty resolver throws UnknownHostException when DNS is down")
	void baselineFailsWhenDnsIsDown() throws Exception {
		HttpClient client = client(QUERY_TIMEOUT, null, dns.address());
		assertThat(call(client)).isEqualTo("A");

		changeDnsTo(Mode.DOWN);
		assertUnknownHost(() -> call(client));
	}

	@Test
	@DisplayName("DNS down: the first request waits for max-wait, the next request uses the last known IP immediately")
	void usesLastKnownIpWhenDnsIsDown() throws Exception {
		HttpClient client = staleClient();
		assertThat(call(client)).isEqualTo("A");

		changeDnsTo(Mode.DOWN);
		assertThat(millis(() -> assertThat(call(client)).isEqualTo("A"))).isBetween(400L, 1000L);

		Thread.sleep(QUERY_TIMEOUT); // wait until the background lookup has finished
		int queriesBefore = dns.queries(HOST);
		assertThat(millis(() -> assertThat(call(client)).isEqualTo("A"))).isLessThan(300L);
		Thread.sleep(200);
		assertThat(dns.queries(HOST)).isEqualTo(queriesBefore);
	}

	@Test
	@DisplayName("Long DNS outage: no repeated wait after a period without requests")
	void noRepeatedWaitDuringLongDnsOutage() throws Exception {
		HttpClient client = staleClient();
		assertThat(call(client)).isEqualTo("A");

		changeDnsTo(Mode.DOWN);
		call(client); // marks the host as failing

		Thread.sleep(RETRY_INTERVAL.multipliedBy(2).plus(QUERY_TIMEOUT)); // no requests for more than two retry intervals
		int queriesBefore = dns.queries(HOST);
		assertThat(millis(() -> assertThat(call(client)).isEqualTo("A"))).isLessThan(300L);
		Thread.sleep(200);
		assertThat(dns.queries(HOST)).isGreaterThan(queriesBefore); // DNS is still retried in the background
	}

	@Test
	@DisplayName("Limitation: DNS recovers during a period without requests, the first request still goes to the old server")
	void firstRequestUsesOldServerAfterDnsRecoversWithoutRequests() throws Exception {
		HttpClient client = staleClient();
		assertThat(call(client)).isEqualTo("A");

		changeDnsTo(Mode.DOWN);
		call(client); // marks the host as failing

		// No requests for more than two retry intervals. Meanwhile GSLB moves to server B,
		// DNS recovers and server A goes down.
		dns.pointTo(Server.B);
		dns.mode(Mode.HEALTHY);
		serviceX.stop(Server.A);
		Thread.sleep(RETRY_INTERVAL.multipliedBy(2).plus(QUERY_TIMEOUT));

		assertThatThrownBy(() -> call(client)).hasCauseInstanceOf(ConnectException.class); // still uses the old IP
		Thread.sleep(200); // the background retry of that request has received the new IP
		assertThat(call(client)).isEqualTo("B");
	}

	@Test
	@DisplayName("DNS answers SERVFAIL: uses the last known IP")
	void usesLastKnownIpOnServfail() throws Exception {
		HttpClient client = staleClient();
		call(client);

		changeDnsTo(Mode.SERVFAIL);
		assertThat(call(client)).isEqualTo("A");
	}

	@Test
	@DisplayName("50 concurrent requests at retry time: only 1 DNS query is sent")
	void sendsOnlyOneQueryForConcurrentRequests() throws Exception {
		HttpClient client = staleClient();
		call(client);
		changeDnsTo(Mode.DOWN);
		call(client);

		Thread.sleep(RETRY_INTERVAL.plus(QUERY_TIMEOUT)); // the retry is now due
		int queriesBefore = dns.queries(HOST);
		List<String> results = Flux.range(0, 50).flatMap(i -> request(client, HOST), 50).collectList().block();
		Thread.sleep(200);

		assertThat(results).hasSize(50).containsOnly("A");
		assertThat(dns.queries(HOST) - queriesBefore).isEqualTo(1);
	}

	@Test
	@DisplayName("DNS recovered: switches to the new IP after the retry")
	void switchesToNewIpAfterDnsRecovers() throws Exception {
		HttpClient client = staleClient();
		call(client);
		changeDnsTo(Mode.DOWN);
		call(client);

		dns.pointTo(Server.B);
		dns.mode(Mode.HEALTHY);
		Thread.sleep(RETRY_INTERVAL.plus(QUERY_TIMEOUT));
		call(client); // this request triggers the background retry
		Thread.sleep(200);
		assertThat(call(client)).isEqualTo("B");
	}

	@Test
	@DisplayName("DNS answers NXDOMAIN: the last known IP is not used and is removed")
	void discardsLastKnownIpOnNxdomain() throws Exception {
		HttpClient client = staleClient();
		call(client);

		changeDnsTo(Mode.NXDOMAIN);
		assertUnknownHost(() -> call(client));
		changeDnsTo(Mode.DOWN);
		assertUnknownHost(() -> call(client));
	}

	@Test
	@DisplayName("Limitation: a host that was never resolved still fails when DNS is down")
	void failsWhenHostWasNeverResolved() {
		dns.mode(Mode.DOWN);
		HttpClient client = staleClient();
		assertUnknownHost(() -> call(client));
	}

	@Test
	@DisplayName("Limitation: the last known IP is no longer used after max-stale")
	void failsWhenLastKnownIpExceedsMaxStale() throws Exception {
		HttpClient client = client(QUERY_TIMEOUT, Duration.ofSeconds(2), dns.address());
		call(client);

		changeDnsTo(Mode.DOWN);
		assertThat(call(client)).isEqualTo("A");
		Thread.sleep(2000);
		assertUnknownHost(() -> call(client));
	}

	@Test
	@DisplayName("Primary DNS down, secondary healthy: gets the latest IP from the secondary")
	void usesSecondaryWhenPrimaryIsDown() throws Exception {
		try (FakeDnsServer secondary = new FakeDnsServer(TTL_SECONDS)) {
			dns.mode(Mode.DOWN);
			Duration queryTimeout = Duration.ofMillis(250); // must be shorter than MAX_WAIT
			HttpClient client = client(queryTimeout, MAX_STALE, dns.address(), secondary.address());
			assertThat(call(client)).isEqualTo("A");

			secondary.pointTo(Server.B);
			waitForTtlToExpire();
			assertThat(call(client)).isEqualTo("B");
		}
	}

	private HttpClient staleClient() {
		return client(QUERY_TIMEOUT, MAX_STALE, dns.address());
	}

	/** @param maxStale null to use the default Netty resolver without a stale cache */
	private static HttpClient client(Duration queryTimeout, Duration maxStale, InetSocketAddress... dnsServers) {
		return HttpClient.create(ConnectionProvider.newConnection())
			.resolver(spec -> spec.queryTimeout(queryTimeout)
				.resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY)
				.searchDomains(List.of())
				.dnsAddressResolverGroupProvider(resolver -> {
					resolver.nameServerProvider(new SequentialDnsServerAddressStreamProvider(dnsServers));
					return maxStale == null ? new DnsAddressResolverGroup(resolver)
							: new StaleIfErrorDnsResolverGroup(resolver, MAX_WAIT, RETRY_INTERVAL, maxStale);
				}));
	}

	private Mono<String> request(HttpClient client, String host) {
		return client.get().uri("http://" + host + ":" + serviceX.port()).responseContent().aggregate().asString();
	}

	private String call(HttpClient client) {
		return request(client, HOST).block(Duration.ofSeconds(10));
	}

	private void changeDnsTo(Mode mode) throws InterruptedException {
		dns.mode(mode);
		waitForTtlToExpire();
	}

	private static void waitForTtlToExpire() throws InterruptedException {
		Thread.sleep(TTL_SECONDS * 1000L + 300);
	}

	private static long millis(Runnable action) {
		long start = System.nanoTime();
		action.run();
		return (System.nanoTime() - start) / 1_000_000;
	}

	private static void assertUnknownHost(ThrowingCallable call) {
		assertThatThrownBy(call).hasCauseInstanceOf(UnknownHostException.class);
	}

}
