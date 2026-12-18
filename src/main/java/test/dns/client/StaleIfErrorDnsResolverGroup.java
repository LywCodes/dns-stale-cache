package test.dns.client;

import io.netty.channel.EventLoop;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.InetSocketAddressResolver;
import io.netty.resolver.NameResolver;
import io.netty.resolver.SimpleNameResolver;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsErrorCauseException;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.FutureListener;
import io.netty.util.concurrent.Promise;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/** DNS resolver that falls back to the last known IPs when DNS fails or responds too slowly. */
public class StaleIfErrorDnsResolverGroup extends DnsAddressResolverGroup {

	/** Last known IPs of a host. failing: the last lookup failed. retryAt: earliest time of the next DNS retry. */
	private record Backup(List<InetAddress> ips, long savedAt, boolean failing, long retryAt) {
	}

	private final ConcurrentMap<String, Backup> backups = new ConcurrentHashMap<>();
	private final long maxWaitMillis;
	private final long retryNanos;
	private final long maxStaleNanos;

	public StaleIfErrorDnsResolverGroup(DnsNameResolverBuilder builder,
										Duration maxWait, Duration retryInterval, Duration maxStale) {
		super(builder);
		this.maxWaitMillis = maxWait.toMillis();
		this.retryNanos = retryInterval.toNanos();
		this.maxStaleNanos = maxStale.toNanos();
	}

	@Override
	protected AddressResolver<InetSocketAddress> newAddressResolver(EventLoop loop, NameResolver<InetAddress> dns) {
		return new InetSocketAddressResolver(loop, new StaleIfErrorResolver(loop, dns));
	}

	private Backup usableBackup(String host) {
		Backup b = backups.get(host);
		return b != null && System.nanoTime() - b.savedAt() < maxStaleNanos ? b : null;
	}

	private void markFailing(String host) {
		long retryAt = System.nanoTime() + retryNanos;
		backups.computeIfPresent(host, (h, b) -> new Backup(b.ips(), b.savedAt(), true, retryAt));
	}

	/** Returns true for only one request per retry interval. */
	private boolean claimRetry(String host, Backup b) {
		long now = System.nanoTime();
		return now - b.retryAt() >= 0
				&& backups.replace(host, b, new Backup(b.ips(), b.savedAt(), true, now + retryNanos));
	}

	/** Returns true when DNS confirms that no IP exists (NXDOMAIN or an empty answer), not when DNS itself fails. */
	private static boolean dnsSaysNoIp(Throwable error) {
		if (!(error instanceof UnknownHostException)) {
			return false;
		}
		Throwable cause = error.getCause();
		return cause == null
				|| (cause instanceof DnsErrorCauseException e && DnsResponseCode.NXDOMAIN.equals(e.getCode()));
	}

	private final class StaleIfErrorResolver extends SimpleNameResolver<InetAddress> {

		private final NameResolver<InetAddress> dns;

		StaleIfErrorResolver(EventLoop loop, NameResolver<InetAddress> dns) {
			super(loop);
			this.dns = dns;
		}

		@Override
		protected void doResolveAll(String host, Promise<List<InetAddress>> promise) {
			Backup backup = usableBackup(host);

			// 1. DNS is failing: return the last known IPs immediately.
			//    One request per retry interval retries DNS in the background.
			if (backup != null && backup.failing()) {
				if (claimRetry(host, backup)) {
					lookup(host);
				}
				promise.trySuccess(backup.ips());
				return;
			}

			// 2. Normal path: query DNS (Netty answers from its own cache while the TTL is valid)
			Future<List<InetAddress>> lookup = lookup(host);

			// 3. No answer within maxWait: return the last known IPs while the lookup continues in the background
			Future<?> timer = backup == null || lookup.isDone() ? null : executor().schedule(() -> {
				if (promise.trySuccess(backup.ips())) {
					markFailing(host);
				}
			}, maxWaitMillis, TimeUnit.MILLISECONDS);

			lookup.addListener((FutureListener<List<InetAddress>>) result -> {
				if (timer != null) {
					timer.cancel(false);
				}
				if (result.isSuccess()) {
					promise.trySuccess(result.getNow());
				} else if (backup != null && !dnsSaysNoIp(result.cause())) {
					promise.trySuccess(backup.ips());
				} else {
					promise.tryFailure(result.cause());
				}
			});
		}

		/** Queries DNS asynchronously. Netty merges concurrent lookups for the same host (single-flight). */
		private Future<List<InetAddress>> lookup(String host) {
			return dns.resolveAll(host).addListener((FutureListener<List<InetAddress>>) result -> {
				if (result.isSuccess()) {
					backups.put(host, new Backup(List.copyOf(result.getNow()), System.nanoTime(), false, 0));
				} else if (dnsSaysNoIp(result.cause())) {
					backups.remove(host);
				} else {
					markFailing(host);
				}
			});
		}

		@Override
		protected void doResolve(String host, Promise<InetAddress> promise) {
			resolveAll(host).addListener((FutureListener<List<InetAddress>>) result -> {
				if (result.isSuccess()) {
					promise.trySuccess(result.getNow().get(0));
				} else {
					promise.tryFailure(result.cause());
				}
			});
		}

		@Override
		public void close() {
			dns.close();
		}
	}
}
