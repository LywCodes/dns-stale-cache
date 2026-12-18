package test.dns.simulation;

import io.netty.resolver.ResolvedAddressTypes;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsServerAddressStreamProvider;
import io.netty.resolver.dns.SingletonDnsServerAddressStreamProvider;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import test.dns.client.ServiceXProperties;
import test.dns.client.StaleIfErrorDnsResolverGroup;

/** Replaces the real DNS with the fake DNS server and provides the clients used for comparison. */
@TestConfiguration(proxyBeanMethods = false)
public class SimulationConfig {

	@Bean
	FakeDnsServer fakeDnsServer(@Value("${simulation.ttl-seconds}") int ttlSeconds) {
		return new FakeDnsServer(ttlSeconds);
	}

	@Bean
	FakeServiceX fakeServiceX(@Value("${simulation.service-x-port}") int port) {
		return new FakeServiceX(port);
	}

	/** Picked up by ServiceXWebClientConfig. */
	@Bean
	DnsServerAddressStreamProvider fakeDnsServers(FakeDnsServer dns) {
		return new SingletonDnsServerAddressStreamProvider(dns.address());
	}

	/** Current behavior: default Netty resolver. Every request opens a new connection. */
	@Bean
	WebClient baselineWebClient(DnsServerAddressStreamProvider dns, ServiceXProperties props,
			@Value("${simulation.service-x-port}") int port) {
		return webClient("http://baseline.service-x.test:" + port, dns, props, false);
	}

	/** Stale cache without a connection pool. Every request opens a new connection. */
	@Bean
	WebClient staleOnlyWebClient(DnsServerAddressStreamProvider dns, ServiceXProperties props,
			@Value("${simulation.service-x-port}") int port) {
		return webClient("http://stale-only.service-x.test:" + port, dns, props, true);
	}

	private static WebClient webClient(String baseUrl, DnsServerAddressStreamProvider dnsServers,
			ServiceXProperties props, boolean stale) {
		ServiceXProperties.Dns dns = props.dns();
		HttpClient httpClient = HttpClient.create(ConnectionProvider.newConnection())
			.resolver(spec -> spec.queryTimeout(dns.queryTimeout())
				.resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY)
				.searchDomains(List.of())
				.dnsAddressResolverGroupProvider(resolver -> {
					resolver.nameServerProvider(dnsServers);
					return stale ? new StaleIfErrorDnsResolverGroup(resolver, dns.maxWait(), dns.retryInterval(), dns.maxStale())
							: new DnsAddressResolverGroup(resolver);
				}));
		return WebClient.builder().baseUrl(baseUrl).clientConnector(new ReactorClientHttpConnector(httpClient)).build();
	}

}
