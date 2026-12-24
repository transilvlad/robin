package com.mimecast.robin.smtp.security;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A Redis, or Redis Sentinel, that answers each command as a test tells it to, or not at all.
 */
final class FakeRedis implements AutoCloseable {

    /**
     * Answers a command.
     */
    @FunctionalInterface
    interface Answer {

        /**
         * @param command The command and its arguments.
         * @return The reply in the Redis protocol, or null to answer nothing.
         * @throws Exception To close the connection without answering.
         */
        String reply(List<String> command) throws Exception;
    }

    private final ServerSocket server = new ServerSocket(0);
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final Answer answer;
    final AtomicInteger accepted = new AtomicInteger();
    final AtomicInteger commands = new AtomicInteger();
    final AtomicInteger open = new AtomicInteger();

    /**
     * @return A Redis that accepts connections and never answers, as a hung Redis does.
     */
    static FakeRedis hung() throws IOException {
        return new FakeRedis(command -> null);
    }

    FakeRedis(Answer answer) throws IOException {
        this.answer = answer;
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    sockets.add(socket);
                    open.incrementAndGet();
                    accepted.incrementAndGet();
                    Thread connection = new Thread(() -> serve(socket));
                    connection.setDaemon(true);
                    connection.start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    private void serve(Socket socket) {
        try (socket) {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String line;
            while ((line = readLine(in)) != null) {
                // A command is an array of bulk strings: *<count>, then $<length> and the bytes of each.
                int count = Integer.parseInt(line.substring(1));
                List<String> command = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    int length = Integer.parseInt(readLine(in).substring(1));
                    command.add(new String(in.readNBytes(length), StandardCharsets.UTF_8));
                    in.readNBytes(2);
                }
                commands.incrementAndGet();
                String reply = answer.reply(command);
                if (reply != null) {
                    out.write(reply.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            }
        } catch (Exception ignored) {
            // The connection closed, or the test closed it.
        } finally {
            open.decrementAndGet();
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int read;
        while ((read = in.read()) != -1) {
            if (read == '\n') {
                return line.toString().strip();
            }
            line.append((char) read);
        }
        return null;
    }

    int port() {
        return server.getLocalPort();
    }

    /**
     * Closes the connections accepted so far and goes on accepting, as a Redis that restarted.
     */
    void dropConnections() throws IOException {
        for (Socket socket : sockets) {
            socket.close();
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
        for (Socket socket : sockets) {
            socket.close();
        }
    }
}
