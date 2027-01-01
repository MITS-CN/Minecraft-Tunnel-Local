package dev.xd1137.playerkernel.viaproxy;

import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import net.raphimc.netminecraft.constants.ConnectionState;
import net.raphimc.netminecraft.constants.MCPipeline;
import net.raphimc.netminecraft.packet.registry.DefaultPacketRegistry;
import net.raphimc.viaproxy.proxy.session.ProxyConnection;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ViaProxyBackendTransportLegacyStateTest {
    @Test
    @SuppressWarnings("unchecked")
    void legacyLoginAdvancesClientEncoderRegistryAsWellAsBackendRegistry() throws Exception {
        EmbeddedChannel client = new EmbeddedChannel();
        EmbeddedChannel backend = new EmbeddedChannel();
        try {
            DefaultPacketRegistry clientRegistry = new DefaultPacketRegistry(false, 763);
            clientRegistry.setConnectionState(ConnectionState.LOGIN);
            client.attr(MCPipeline.PACKET_REGISTRY_ATTRIBUTE_KEY).set(clientRegistry);
            DefaultPacketRegistry backendRegistry = new DefaultPacketRegistry(false, 763);
            backendRegistry.setConnectionState(ConnectionState.LOGIN);
            backend.attr(MCPipeline.PACKET_REGISTRY_ATTRIBUTE_KEY).set(backendRegistry);
            ProxyConnection secondary = new ProxyConnection(new ChannelInitializer<Channel>() {
                @Override
                protected void initChannel(final Channel channel) {
                }
            }, client) {
                @Override
                public Channel getChannel() {
                    return backend;
                }
            };
            ViaProxyBackendTransport transport = new ViaProxyBackendTransport(secondary, UUID.randomUUID());
            Field field = ViaProxyBackendTransport.class.getDeclaredField("secondary");
            field.setAccessible(true);
            ((AtomicReference<ProxyConnection>) field.get(transport)).set(secondary);

            transport.advanceLegacyLoginToPlay();

            assertEquals(ConnectionState.PLAY, secondary.getC2pConnectionState());
            assertEquals(ConnectionState.PLAY, secondary.getP2sConnectionState());
            assertEquals(ConnectionState.PLAY,
                    client.attr(MCPipeline.PACKET_REGISTRY_ATTRIBUTE_KEY).get().getConnectionState(),
                    "held PLAY packets would otherwise be encoded with the stale client-side registry");
            assertEquals(ConnectionState.PLAY,
                    backend.attr(MCPipeline.PACKET_REGISTRY_ATTRIBUTE_KEY).get().getConnectionState());
        } finally {
            client.finishAndReleaseAll();
            backend.finishAndReleaseAll();
        }
    }
}
