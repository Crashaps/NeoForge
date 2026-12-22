package forge.neo.net;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.ScheduledFuture;

/** Issues one-use play tickets for a single dedicated room. */
public final class CloudRoomAdmission {
    private static final AttributeKey<String> MEMBER = AttributeKey.valueOf("forge.cloud.member");
    private static final String PROTOCOL = "NEOCLOUD/1 ";
    private static final int TOKEN_BYTES = 32;
    private static final int FRAME_BYTES = PROTOCOL.length() + 43 + 1;
    private static final int MAX_TICKETS = 1024;
    private static final long TICKET_LIFETIME = TimeUnit.SECONDS.toNanos(45);
    private static final Pattern MEMBER_ID = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final SSLContext tls;
    private final Predicate<String> allowedMember;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Grant> tickets = new HashMap<>();

    public CloudRoomAdmission(final SSLContext tls, final Predicate<String> allowedMember) {
        this.tls = Objects.requireNonNull(tls);
        this.allowedMember = Objects.requireNonNull(allowedMember);
    }

    /** Called over the room's private control pipe after the provisioner authorizes the member. */
    public synchronized String grant(final String memberId) {
        if (memberId == null || !MEMBER_ID.matcher(memberId).matches()) {
            throw new IllegalArgumentException("Invalid room member ID.");
        }
        final long now = System.nanoTime();
        tickets.values().removeIf(grant -> expired(grant, now));
        if (tickets.size() >= MAX_TICKETS) {
            throw new IllegalStateException("Too many pending room tickets.");
        }
        final byte[] secret = new byte[TOKEN_BYTES];
        String token;
        do {
            random.nextBytes(secret);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        } while (tickets.putIfAbsent(token, new Grant(memberId, now)) != null);
        return token;
    }

    public synchronized void revoke(final String memberId) {
        tickets.values().removeIf(grant -> grant.memberId().equals(memberId));
    }

    /**
     * Installs TLS and admission ahead of every Forge codec.
     * Gate removal hands off the byte stream only after the acknowledgment has been written.
     */
    public void install(final ChannelPipeline pipeline) {
        final SSLEngine engine = tls.createSSLEngine();
        engine.setUseClientMode(false);
        engine.setEnabledProtocols(new String[] { "TLSv1.3", "TLSv1.2" });
        final SslHandler ssl = new SslHandler(engine);
        ssl.setHandshakeTimeoutMillis(8_000);
        pipeline.addLast("cloudTls", ssl);
        pipeline.addLast("cloudAdmission", new AdmissionGate());
    }

    private synchronized String consume(final String ticket) {
        final Grant grant = tickets.remove(ticket);
        return grant == null || expired(grant, System.nanoTime()) ? null : grant.memberId();
    }

    private static boolean expired(final Grant grant, final long now) {
        return now - grant.issuedAt() >= TICKET_LIFETIME;
    }

    private record Grant(String memberId, long issuedAt) {}

    private final class AdmissionGate extends ByteToMessageDecoder {
        private ScheduledFuture<?> deadline;
        private boolean responded;

        @Override
        public void handlerAdded(final ChannelHandlerContext context) {
            deadline = context.executor().schedule(() -> context.close(), 12, TimeUnit.SECONDS);
        }

        @Override
        protected void handlerRemoved0(final ChannelHandlerContext context) {
            deadline.cancel(false);
        }

        @Override
        protected void decode(final ChannelHandlerContext context, final ByteBuf input, final List<Object> out) {
            final int bytes = input.readableBytes();
            if (responded || bytes > FRAME_BYTES) {
                input.skipBytes(bytes);
                context.close();
                return;
            }
            if (bytes < FRAME_BYTES) {
                if (input.bytesBefore((byte) '\n') >= 0) {
                    input.skipBytes(bytes);
                    deny(context);
                }
                return;
            }
            final String line = input.readCharSequence(FRAME_BYTES, StandardCharsets.US_ASCII).toString();
            final String token = line.substring(PROTOCOL.length(), FRAME_BYTES - 1);
            final String member = line.startsWith(PROTOCOL) && line.endsWith("\n") && TOKEN.matcher(token).matches()
                    ? consume(token) : null;
            if (member == null || !allowedMember.test(member)) {
                deny(context);
                return;
            }

            responded = true;
            context.channel().attr(MEMBER).set(member);
            context.writeAndFlush(ascii("OK\n")).addListener((ChannelFutureListener) future -> {
                if (future.isSuccess() && context.channel().isActive()) {
                    context.pipeline().remove(this);
                } else {
                    context.close();
                }
            });
        }

        private void deny(final ChannelHandlerContext context) {
            responded = true;
            context.writeAndFlush(ascii("DENIED\n")).addListener(ChannelFutureListener.CLOSE);
        }

        private ByteBuf ascii(final String text) {
            return Unpooled.copiedBuffer(text, StandardCharsets.US_ASCII);
        }
    }
}
