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
import io.netty.resolver.dns.DnsNameResolverTimeoutException;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** DNS resolver that falls back to the last known IPs when DNS fails or responds too slowly. */
public class StaleIfErrorDnsResolverGroup extends DnsAddressResolverGroup {

	private static final Logger log = LoggerFactory.getLogger(StaleIfErrorDnsResolverGroup.class);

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
		if (b == null || System.nanoTime() - b.savedAt() < maxStaleNanos) {
			return b;
		}
		// Expired: only one request removes it, so the warning is logged once
		if (backups.remove(host, b) && b.failing()) {
			log.warn("Last known IPs {} of {} are older than {} s and are no longer used. Requests fail until DNS answers",
					addresses(b.ips()), host, TimeUnit.NANOSECONDS.toSeconds(maxStaleNanos));
		}
		return null;
	}

	private void markFailing(String host, String reason) {
		long retryAt = System.nanoTime() + retryNanos;
		Backup[] previous = new Backup[1];
		backups.computeIfPresent(host, (h, b) -> {
			previous[0] = b;
			return new Backup(b.ips(), b.savedAt(), true, retryAt);
		});
		if (previous[0] != null && !previous[0].failing()) {
			log.warn("DNS lookup for {} failed ({}). Using last known IPs {} and retrying every {} s",
					host, reason, addresses(previous[0].ips()), TimeUnit.NANOSECONDS.toSeconds(retryNanos));
		}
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

	private static String reason(Throwable error) {
		Throwable root = error;
		while (root.getCause() != null) {
			root = root.getCause();
		}
		return root instanceof DnsNameResolverTimeoutException ? "DNS query timed out" : root.getMessage();
	}

	private static List<String> addresses(List<InetAddress> ips) {
		return ips.stream().map(InetAddress::getHostAddress).toList();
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
					markFailing(host, "no answer within " + maxWaitMillis + " ms");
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
					List<InetAddress> ips = List.copyOf(result.getNow());
					Backup previous = backups.put(host, new Backup(ips, System.nanoTime(), false, 0));
					if (previous != null && previous.failing()) {
						log.info("DNS lookup for {} recovered. Using IPs {} (previously {})",
								host, addresses(ips), addresses(previous.ips()));
					}
				} else if (dnsSaysNoIp(result.cause())) {
					Backup removed = backups.remove(host);
					if (removed != null) {
						log.warn("DNS reports that {} has no IP address. Last known IPs {} removed",
								host, addresses(removed.ips()));
					}
				} else {
					markFailing(host, reason(result.cause()));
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
