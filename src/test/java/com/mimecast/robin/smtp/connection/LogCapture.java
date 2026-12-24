package com.mimecast.robin.smtp.connection;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Captures what the current thread logs through a class logger, so tests running in parallel do not mix.
 */
public final class LogCapture extends AbstractAppender implements AutoCloseable {

    /**
     * Counter giving each capture a unique appender name, as a logger keeps one appender per name.
     */
    private static final AtomicInteger COUNT = new AtomicInteger();

    /**
     * Logger captured.
     */
    private final Logger logger;

    /**
     * Logger level before capturing, restored on close.
     */
    private final Level previousLevel;

    /**
     * Thread whose events are kept.
     */
    private final long thread = Thread.currentThread().threadId();

    /**
     * Keeps the events of every thread instead.
     */
    private volatile boolean anyThread = false;

    /**
     * Formatted messages captured.
     */
    private final List<String> messages = new CopyOnWriteArrayList<>();

    /**
     * Constructs a new LogCapture instance and starts capturing at INFO, whatever level other tests left.
     *
     * @param type Class whose logger to capture.
     */
    public LogCapture(Class<?> type) {
        this(type.getName());
    }

    /**
     * Constructs a new LogCapture instance for a logger that is not named after a class.
     *
     * @param name Name of the logger to capture.
     */
    public LogCapture(String name) {
        super("log-capture-" + COUNT.incrementAndGet(), null, null, true, Property.EMPTY_ARRAY);
        logger = (Logger) LogManager.getLogger(name);
        previousLevel = logger.getLevel();
        start();
        logger.addAppender(this);
        logger.setLevel(Level.INFO);
    }

    /**
     * Keeps the events of every thread, for code that logs on threads of its own.
     *
     * @return Self.
     */
    public LogCapture anyThread() {
        anyThread = true;
        return this;
    }

    @Override
    public void append(LogEvent event) {
        if (anyThread || event.getThreadId() == thread) {
            messages.add(event.getMessage().getFormattedMessage());
        }
    }

    /**
     * Gets the messages captured, one per line.
     *
     * @return Messages.
     */
    public String getLog() {
        return String.join("\n", messages);
    }

    @Override
    public void close() {
        logger.removeAppender(this);
        logger.setLevel(previousLevel);
        stop();
    }
}
