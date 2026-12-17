package app.safesky.network;

import java.io.IOException;

/** One UDP flow to the API. {@link DatagramTransport} is the real one; tests inject a fake. */
interface UdpTransport {

    /** Resolves the host and binds a socket on a new local port. */
    void open() throws IOException;

    /** Sends one datagram. Throws an {@link IOException}, classified by {@link UdpTransportFailure#classify}. */
    void send(byte[] datagram) throws IOException;

    /** The next datagram received, or {@code null} when none came within {@code timeoutMillis}. */
    byte[] receive(int timeoutMillis) throws IOException;

    /** Drops late replies to an earlier datagram. */
    void drain();

    void close();
}
