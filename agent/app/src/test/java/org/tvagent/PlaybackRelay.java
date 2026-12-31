package org.tvagent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Scripted loopback responses. A null body means HTTP 503. No external traffic. */
final class PlaybackRelay implements AutoCloseable {
    final AtomicInteger calls = new AtomicInteger();
    final CountDownLatch arrived = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    private final ServerSocket server;
    private final Thread worker;
    volatile String token;
    volatile String path;
    private volatile Exception error;

    PlaybackRelay(boolean hold, String... responses) throws IOException {
        server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        if (!hold) release.countDown();
        worker = new Thread(() -> {
            try {
                while (!server.isClosed()) {
                    try (Socket client = server.accept()) {
                        client.setSoTimeout(5000);
                        BufferedReader in = new BufferedReader(new InputStreamReader(
                                client.getInputStream(), StandardCharsets.US_ASCII));
                        String request = in.readLine();
                        if (request == null) continue;
                        path = request.split(" ")[1];
                        String line;
                        while ((line = in.readLine()) != null && !line.isEmpty()) {
                            if (line.regionMatches(true, 0, "X-Device-Token:", 0, 15))
                                token = line.substring(15).trim();
                        }
                        int n = calls.getAndIncrement();
                        String body = n < responses.length ? responses[n] : null;
                        byte[] bytes = (body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8);
                        OutputStream out = client.getOutputStream();
                        out.write(("HTTP/1.1 " + (body == null ? "503 Busy" : "200 OK")
                                + "\r\nConnection: close\r\nContent-Length: " + bytes.length
                                + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        arrived.countDown();
                        if (!release.await(55, TimeUnit.SECONDS)) throw new IOException("unreleased body");
                        out.write(bytes);
                    }
                }
            } catch (Exception e) {
                if (!server.isClosed()) error = e;
            }
        }, "playback-test-relay");
        worker.setDaemon(true);
        worker.start();
    }

    String address() {
        return "ws://127.0.0.1:" + server.getLocalPort() + "/ws";
    }

    @Override public void close() throws Exception {
        server.close();
        release.countDown();
        worker.join(6000);
        if (worker.isAlive()) throw new AssertionError("relay did not stop");
        if (error != null) throw error;
    }
}
