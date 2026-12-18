package test.dns.simulation;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.dns.DatagramDnsQuery;
import io.netty.handler.codec.dns.DatagramDnsQueryDecoder;
import io.netty.handler.codec.dns.DatagramDnsResponse;
import io.netty.handler.codec.dns.DatagramDnsResponseEncoder;
import io.netty.handler.codec.dns.DefaultDnsRawRecord;
import io.netty.handler.codec.dns.DnsQuestion;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.handler.codec.dns.DnsSection;
import io.netty.util.NetUtil;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Local DNS server whose state can be changed at any time to simulate DNS failures. */
public class FakeDnsServer implements AutoCloseable {

	public enum Mode {

		/** Answers normally. */
		HEALTHY,
		/** Does not answer at all, so the client times out. */
		DOWN,
		/** Answers with a server error. */
		SERVFAIL,
		/** Answers that the name does not exist. */
		NXDOMAIN

	}

	private final EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());

	private final Map<String, Integer> queries = new ConcurrentHashMap<>();

	private final int ttlSeconds;

	private final Channel channel;

	private volatile Mode mode = Mode.HEALTHY;

	private volatile String ip = FakeServiceX.Server.A.ip();

	public FakeDnsServer(int ttlSeconds) {
		this.ttlSeconds = ttlSeconds;
		this.channel = new Bootstrap().group(group)
			.channel(NioDatagramChannel.class)
			.handler(new ChannelInitializer<>() {
				@Override
				protected void initChannel(Channel ch) {
					ch.pipeline().addLast(new DatagramDnsQueryDecoder(), new DatagramDnsResponseEncoder(), new Answer());
				}
			})
			.bind("127.0.0.1", 0)
			.syncUninterruptibly()
			.channel();
	}

	public InetSocketAddress address() {
		return (InetSocketAddress) channel.localAddress();
	}

	public void mode(Mode mode) {
		this.mode = mode;
	}

	public Mode mode() {
		return mode;
	}

	/** Simulates GSLB moving the name to another server. */
	public void pointTo(FakeServiceX.Server server) {
		this.ip = server.ip();
	}

	/** Number of DNS queries received for this host. */
	public int queries(String host) {
		return queries.getOrDefault(host, 0);
	}

	@Override
	public void close() {
		channel.close().syncUninterruptibly();
		group.shutdownGracefully();
	}

	private final class Answer extends SimpleChannelInboundHandler<DatagramDnsQuery> {

		@Override
		protected void channelRead0(ChannelHandlerContext ctx, DatagramDnsQuery query) {
			DnsQuestion question = query.recordAt(DnsSection.QUESTION);
			queries.merge(question.name().replaceAll("\\.$", ""), 1, Integer::sum);

			Mode now = mode;
			if (now == Mode.DOWN) {
				return;
			}
			DatagramDnsResponse response = new DatagramDnsResponse(query.recipient(), query.sender(), query.id());
			response.addRecord(DnsSection.QUESTION, question);
			switch (now) {
				case SERVFAIL -> response.setCode(DnsResponseCode.SERVFAIL);
				case NXDOMAIN -> response.setCode(DnsResponseCode.NXDOMAIN);
				default -> response.addRecord(DnsSection.ANSWER, new DefaultDnsRawRecord(question.name(),
						DnsRecordType.A, ttlSeconds, Unpooled.wrappedBuffer(NetUtil.createByteArrayFromIpAddressString(ip))));
			}
			ctx.writeAndFlush(response);
		}

	}

}
