package app.safesky.network;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;

/** The real transport: a {@link DatagramSocket} on an ephemeral port, the host resolved at {@link #open()}. */
final class DatagramTransport implements UdpTransport {

    private final String host;
    private final int port;
    private final byte[] buffer = new byte[65535];
    private DatagramSocket socket;
    private InetSocketAddress target;

    DatagramTransport(String host, int port) {
        this.host = host;
        this.port = port;
    }

    @Override
    public void open() throws IOException {
        // Resolved at every open: a rebind after a network change never reuses a stale address.
        target = new InetSocketAddress(InetAddress.getByName(host), port);
        socket = new DatagramSocket();
    }

    @Override
    public void send(byte[] datagram) throws IOException {
        DatagramSocket s = socket;
        if (s == null) {
            throw new UdpTransportFailure(UdpTransportFailure.Kind.DEAD_SOCKET, "UDP: the socket is closed");
        }
        s.send(new DatagramPacket(datagram, datagram.length, target));
    }

    @Override
    public byte[] receive(int timeoutMillis) throws IOException {
        DatagramSocket s = socket;
        if (s == null) {
            throw new UdpTransportFailure(UdpTransportFailure.Kind.DEAD_SOCKET, "UDP: the socket is closed");
        }
        s.setSoTimeout(Math.max(1, timeoutMillis));
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        try {
            s.receive(packet);
        } catch (SocketTimeoutException e) {
            return null;
        }
        return Arrays.copyOfRange(packet.getData(), packet.getOffset(), packet.getOffset() + packet.getLength());
    }

    @Override
    public void drain() {
        DatagramSocket s = socket;
        if (s == null) {
            return;
        }
        try {
            s.setSoTimeout(1);
            while (true) {
                s.receive(new DatagramPacket(buffer, buffer.length));
            }
        } catch (IOException e) {
            // Nothing left to read.
        }
    }

    @Override
    public void close() {
        if (socket != null) {
            socket.close();
        }
        socket = null;
        target = null;
    }
}
