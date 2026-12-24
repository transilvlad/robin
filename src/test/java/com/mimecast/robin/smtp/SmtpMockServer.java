package com.mimecast.robin.smtp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * SMTP server for tests of clients.
 * <p>It accepts every command but a recipient whose address starts with {@code refused}, and keeps the
 * commands and the messages it was sent.
 */
public class SmtpMockServer implements AutoCloseable {
    private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    private final List<String> commands = new CopyOnWriteArrayList<>();
    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();

    /**
     * Constructs a new SmtpMockServer instance listening at a free port of the loopback address.
     *
     * @throws IOException Unable to listen.
     */
    public SmtpMockServer() throws IOException {
        Thread.ofVirtual().start(this::serve);
    }

    /**
     * Gets the port listened at.
     *
     * @return Port number.
     */
    public int getPort() {
        return server.getLocalPort();
    }

    /**
     * Gets the commands received so far, over every connection.
     *
     * @return List of String.
     */
    public List<String> getCommands() {
        return commands;
    }

    /**
     * Gets the messages received so far, each without the line of its end.
     *
     * @return List of String.
     */
    public List<String> getMessages() {
        return messages;
    }

    private void serve() {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                sockets.add(socket);
                converse(socket);
            } catch (IOException e) {
                // Closed, or the client left.
            }
        }
    }

    private void converse(Socket socket) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        OutputStream out = socket.getOutputStream();
        reply(out, "220 mock.example ESMTP");

        StringBuilder message = null;
        String line;
        while ((line = in.readLine()) != null) {
            if (message != null) {
                if (line.equals(".")) {
                    messages.add(message.toString());
                    message = null;
                    reply(out, "250 2.0.0 Received");
                } else {
                    message.append(line).append("\r\n");
                }
                continue;
            }

            commands.add(line);
            String command = line.toUpperCase();
            if (command.equals("DATA")) {
                message = new StringBuilder();
                reply(out, "354 Ready and willing");
            } else if (command.startsWith("RCPT TO:<REFUSED")) {
                reply(out, "550 5.1.1 Unknown recipient");
            } else if (command.equals("QUIT")) {
                reply(out, "221 2.0.0 Closing");
                return;
            } else {
                reply(out, "250 2.0.0 OK");
            }
        }
    }

    private void reply(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * Stops listening and closes the connections still open, as a server that goes away does.
     *
     * @throws IOException Unable to close.
     */
    @Override
    public void close() throws IOException {
        server.close();
        for (Socket socket : sockets) {
            socket.close();
        }
    }
}
