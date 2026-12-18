package test.dns.simulation;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/** Target service running on two IPs. Each server responds with its own name, which shows the IP that was used. */
public class FakeServiceX implements AutoCloseable {

	public enum Server {

		A("127.0.0.1"), B("127.0.0.2");

		private final String ip;

		Server(String ip) {
			this.ip = ip;
		}

		public String ip() {
			return ip;
		}

	}

	private final DisposableServer a;

	private final DisposableServer b;

	/** @param port 0 for a random port */
	public FakeServiceX(int port) {
		this.a = start(Server.A, port);
		this.b = start(Server.B, a.port());
	}

	public int port() {
		return a.port();
	}

	/** Stops one server, for example to simulate the old server going down after a GSLB change. */
	public void stop(Server server) {
		(server == Server.A ? a : b).disposeNow();
	}

	@Override
	public void close() {
		a.disposeNow();
		b.disposeNow();
	}

	private static DisposableServer start(Server server, int port) {
		return HttpServer.create()
			.host(server.ip())
			.port(port)
			.handle((request, response) -> response.sendString(Mono.just(server.name())))
			.bindNow();
	}

}
