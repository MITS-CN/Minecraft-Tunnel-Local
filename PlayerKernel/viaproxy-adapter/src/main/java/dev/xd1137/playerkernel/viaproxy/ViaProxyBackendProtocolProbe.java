package dev.xd1137.playerkernel.viaproxy;

import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;
import dev.xd1137.playerkernel.session.BackendEndpoint;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the protocol advertised by a Java backend's side-effect-free status endpoint.
 * The lobby backend and handoff target need not run the same protocol, so the primary
 * connection's server version must not be used as the secondary target version.
 */
final class ViaProxyBackendProtocolProbe {
    private static final int CONNECT_TIMEOUT_MS = 1500;
    private static final int READ_TIMEOUT_MS = 2500;
    private static final int MAX_STATUS_BYTES = 256 * 1024;
    private static final Pattern PROTOCOL = Pattern.compile("\"protocol\"\\s*:\\s*(-?\\d+)\\s*(?=[,}])");

    private ViaProxyBackendProtocolProbe() {
    }

    static ProtocolVersion probe(final BackendEndpoint endpoint) throws IOException {
        Objects.requireNonNull(endpoint, "endpoint");
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(endpoint.host(), endpoint.port()), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(READ_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            final OutputStream out = socket.getOutputStream();
            writeHandshake(out, endpoint);
            out.write(new byte[]{0x01, 0x00}); // status request: frame length 1, packet id 0
            out.flush();
            final DataInputStream in = new DataInputStream(socket.getInputStream());
            final int frameLength = readVarInt(in);
            if (frameLength <= 0 || frameLength > MAX_STATUS_BYTES) {
                throw new IOException("invalid status frame length: " + frameLength);
            }
            final byte[] frame = new byte[frameLength];
            in.readFully(frame);
            final int packetId = readVarInt(frame, 0);
            if (packetId != 0) {
                throw new IOException("unexpected status packet id: " + packetId);
            }
            final int idSize = varIntSize(frame, 0);
            final int jsonLength = readVarInt(frame, idSize);
            final int jsonOffset = idSize + varIntSize(frame, idSize);
            if (jsonLength < 0 || jsonOffset + jsonLength > frame.length) {
                throw new IOException("invalid status JSON length: " + jsonLength);
            }
            final String json = new String(frame, jsonOffset, jsonLength, StandardCharsets.UTF_8);
            final int version = parseProtocol(json);
            final ProtocolVersion protocol = ProtocolVersion.getProtocol(version);
            if (protocol == null || !protocol.isKnown()) {
                throw new IOException("backend advertised unsupported protocol " + version);
            }
            return protocol;
        }
    }

    static int parseProtocol(final String json) throws IOException {
        final int versionStart = json.indexOf("\"version\"");
        if (versionStart < 0) {
            throw new IOException("status response has no version object");
        }
        final int objectStart = json.indexOf('{', versionStart);
        final int objectEnd = objectStart < 0 ? -1 : json.indexOf('}', objectStart);
        if (objectStart < 0 || objectEnd < 0) {
            throw new IOException("status response has malformed version object");
        }
        final Matcher matcher = PROTOCOL.matcher(json.substring(objectStart, objectEnd + 1));
        if (!matcher.find()) {
            throw new IOException("status response has no protocol number");
        }
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException failure) {
            throw new IOException("status response has an invalid protocol number", failure);
        }
    }

    private static void writeHandshake(final OutputStream out, final BackendEndpoint endpoint) throws IOException {
        final ByteArrayOutputStream payload = new ByteArrayOutputStream();
        writeVarInt(payload, 0); // handshake packet id
        writeVarInt(payload, -1); // protocol: status requests do not select a play version
        final byte[] host = endpoint.host().getBytes(StandardCharsets.UTF_8);
        writeVarInt(payload, host.length);
        payload.write(host);
        payload.write((endpoint.port() >>> 8) & 0xFF);
        payload.write(endpoint.port() & 0xFF);
        writeVarInt(payload, 1); // next state: status
        writeVarInt(out, payload.size());
        payload.writeTo(out);
    }

    private static void writeVarInt(final OutputStream out, int value) throws IOException {
        do {
            int b = value & 0x7F;
            value >>>= 7;
            if (value != 0) {
                b |= 0x80;
            }
            out.write(b);
        } while (value != 0);
    }

    private static int readVarInt(final DataInputStream in) throws IOException {
        int value = 0;
        for (int i = 0; i < 5; i++) {
            final int b = in.readUnsignedByte();
            value |= (b & 0x7F) << (i * 7);
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("VarInt is too long");
    }

    private static int readVarInt(final byte[] data, final int offset) throws IOException {
        int value = 0;
        for (int i = 0; i < 5; i++) {
            if (offset + i >= data.length) {
                throw new IOException("truncated VarInt");
            }
            final int b = data[offset + i] & 0xFF;
            value |= (b & 0x7F) << (i * 7);
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("VarInt is too long");
    }

    private static int varIntSize(final byte[] data, final int offset) throws IOException {
        for (int i = 0; i < 5; i++) {
            if (offset + i >= data.length) {
                throw new IOException("truncated VarInt");
            }
            if ((data[offset + i] & 0x80) == 0) {
                return i + 1;
            }
        }
        throw new IOException("VarInt is too long");
    }
}
