package test.dns.client;

import io.netty.channel.ChannelOption;
import io.netty.resolver.ResolvedAddressTypes;
import io.netty.resolver.dns.DnsServerAddressStreamProvider;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ServiceXProperties.class)
public class ServiceXWebClientConfig {

	@Bean(destroyMethod = "dispose")
	ConnectionProvider serviceXPool(ServiceXProperties props) {
		ServiceXProperties.Pool pool = props.pool();
		return ConnectionProvider.builder("service-x")
			.maxConnections(pool.maxConnections())
			.pendingAcquireTimeout(pool.pendingAcquireTimeout())
			.maxIdleTime(pool.maxIdleTime())
			.maxLifeTime(pool.maxLifeTime())
			.maxLifeTimeVariance(pool.maxLifeTimeVariance())
			.evictInBackground(pool.evictInterval())
			.build();
	}

	/**
	 * Use a single bean for the whole application, because the last known IPs are stored inside it.
	 * @param dnsServers empty in production, so Netty reads /etc/resolv.conf. Only provided by tests and the simulation.
	 */
	@Bean
	WebClient serviceXWebClient(WebClient.Builder builder, ConnectionProvider serviceXPool, ServiceXProperties props,
			ObjectProvider<DnsServerAddressStreamProvider> dnsServers) {
		ServiceXProperties.Dns dns = props.dns();
		HttpClient httpClient = HttpClient.create(serviceXPool)
			.resolver(spec -> spec
				.queryTimeout(dns.queryTimeout())
				// The next two settings are required. Without them, an IPv6 or search domain answer can be mistaken for "no IP exists"
				.resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY)
				.searchDomains(List.of())
				.dnsAddressResolverGroupProvider(resolver -> {
					dnsServers.ifAvailable(resolver::nameServerProvider);
					return new StaleIfErrorDnsResolverGroup(resolver, dns.maxWait(), dns.retryInterval(), dns.maxStale());
				}))
			.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) props.connectTimeout().toMillis())
			.responseTimeout(props.responseTimeout());

		return builder.baseUrl(props.baseUrl()).clientConnector(new ReactorClientHttpConnector(httpClient)).build();
	}

}
