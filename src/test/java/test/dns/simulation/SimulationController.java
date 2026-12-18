package test.dns.simulation;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * <pre>
 * GET  /call        call service-x through all three clients
 * POST /dns/down    change the DNS state (healthy, down, servfail, nxdomain)
 * POST /gslb/b      point service-x to another server (a, b)
 * </pre>
 */
@RestController
@Profile("simulation")
class SimulationController {

	private final FakeDnsServer dns;

	private final Map<String, WebClient> clients = new LinkedHashMap<>();

	SimulationController(FakeDnsServer dns, @Qualifier("baselineWebClient") WebClient baseline,
			@Qualifier("staleOnlyWebClient") WebClient staleOnly,
			@Qualifier("serviceXWebClient") WebClient fullSolution) {
		this.dns = dns;
		clients.put("baseline", baseline);
		clients.put("stale-only", staleOnly);
		clients.put("full-solution", fullSolution);
	}

	@GetMapping(path = "/call", produces = "text/plain;charset=UTF-8")
	Mono<String> call() {
		return Flux.fromIterable(clients.entrySet())
			.concatMap(client -> call(client.getKey(), client.getValue()))
			.startWith("DNS status: " + dns.mode())
			.collectList()
			.map(lines -> String.join("\n", lines) + "\n");
	}

	@PostMapping("/dns/{mode}")
	String dns(@PathVariable String mode) {
		dns.mode(FakeDnsServer.Mode.valueOf(mode.toUpperCase()));
		return "DNS status changed to " + dns.mode() + "\n";
	}

	@PostMapping("/gslb/{server}")
	String gslb(@PathVariable String server) {
		dns.pointTo(FakeServiceX.Server.valueOf(server.toUpperCase()));
		return "GSLB now points to server " + server.toUpperCase() + "\n";
	}

	private Mono<String> call(String name, WebClient client) {
		return Mono.defer(() -> {
			String host = name + ".service-x.test";
			int queriesBefore = dns.queries(host);
			long start = System.nanoTime();
			return client.get()
				.retrieve()
				.bodyToMono(String.class)
				.map(server -> "SUCCESS from server " + server)
				.onErrorResume(WebClientRequestException.class, e -> Mono.just("FAILED " + e.getCause()))
				.map(result -> "%5d ms  %s".formatted((System.nanoTime() - start) / 1_000_000, result))
				.delayElement(Duration.ofMillis(100)) // also count a retry sent in the background
				.map(result -> "%-13s  DNS query: %-3s  %s".formatted(name,
						dns.queries(host) > queriesBefore ? "yes" : "no", result));
		});
	}

}
