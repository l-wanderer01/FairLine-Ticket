package com.example.SKALA_Mini_Project_1.seatintegration;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** TCP proxy between the application and Redis, so that a test can break the real connection. */
final class RedisFaultProxy implements AutoCloseable {
    enum Mode {
        FORWARD,
        /** Open connections are closed and new ones are closed at once: Redis is down. */
        DISCONNECT,
        /** Requests do not reach Redis and nothing is answered: Redis hangs. */
        HANG,
        /** Redis receives and runs the requests, but its replies are dropped. */
        DROP_REPLIES
    }

    private final ServerSocket server;
    private final InetSocketAddress redis;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private volatile Mode mode = Mode.FORWARD;

    RedisFaultProxy(String host, int port) {
        try {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        redis = new InetSocketAddress(host, port);
        start(this::accept);
    }

    int port() {
        return server.getLocalPort();
    }

    void set(Mode next) {
        Mode previous = mode;
        mode = next;
        // After a dropped reply the connection is out of step, so recovery starts with new connections.
        if (next == Mode.DISCONNECT || (next == Mode.FORWARD && previous != Mode.FORWARD)) {
            closeConnections();
        }
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                if (mode == Mode.DISCONNECT) {
                    client.close();
                    continue;
                }
                Socket upstream = new Socket();
                upstream.connect(redis, 2000);
                sockets.add(client);
                sockets.add(upstream);
                start(() -> copy(client, upstream, Mode.HANG));
                start(() -> copy(upstream, client, Mode.DROP_REPLIES));
            } catch (IOException e) {
                // The server socket was closed, or one connection failed. The loop condition decides.
            }
        }
    }

    private void copy(Socket from, Socket to, Mode discardIn) {
        try (from; to) {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] buffer = new byte[8192];
            for (int read; (read = in.read(buffer)) >= 0; ) {
                if (mode != discardIn) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            }
        } catch (IOException e) {
            // One side closed the connection.
        } finally {
            sockets.remove(from);
            sockets.remove(to);
        }
    }

    private void closeConnections() {
        for (Socket socket : sockets) {
            try {
                socket.close();
            } catch (IOException e) {
                // Already closed.
            }
        }
    }

    private static void start(Runnable task) {
        Thread thread = new Thread(task, "redis-fault-proxy");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void close() throws IOException {
        server.close();
        closeConnections();
    }
}
