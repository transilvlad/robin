package com.mimecast.robin.queue;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Error text, such as a remote server's reply, is stored in a form both SQL databases accept.
 */
class SqlQueueErrorTextTest {

    @Test
    void nulCharactersAreDropped() {
        assertEquals("550 Rejected", SQLQueueDatabase.storedErrorText("550 Rej\0ected\0"));
        assertEquals("451 Try later", SQLQueueDatabase.storedErrorText("451 Try later"));
        assertNull(SQLQueueDatabase.storedErrorText(null));
    }

    @Test
    void longTextIsShortenedWithoutSplittingACharacter() {
        assertEquals(16_000, SQLQueueDatabase.storedErrorText("x".repeat(20_000)).length());

        String text = "x".repeat(15_999) + "\uD83D\uDE00" + "x".repeat(10);
        assertEquals("x".repeat(15_999), SQLQueueDatabase.storedErrorText(text),
                "A character that does not fit whole is left out");
    }

    @Test
    void charactersTheColumnDoesNotHoldAreReplaced() {
        String reply = "550 5.1.1 Bo\u00eete inconnue \u2713 \uD83D\uDE00";
        assertEquals(reply, SQLQueueDatabase.storedErrorText(reply, SQLQueueDatabase.TextRange.UNICODE));
        assertEquals("550 5.1.1 Bo\u00eete inconnue \u2713 ?",
                SQLQueueDatabase.storedErrorText(reply, SQLQueueDatabase.TextRange.BMP));
        assertEquals("550 5.1.1 Bo?te inconnue ? ?",
                SQLQueueDatabase.storedErrorText(reply, SQLQueueDatabase.TextRange.ASCII));
    }

    @Test
    void aMariaDbColumnHoldsTheCharactersOfItsCharacterSet() {
        assertEquals(SQLQueueDatabase.TextRange.UNICODE, QueueMariaDB.textRange("utf8mb4"));
        assertEquals(SQLQueueDatabase.TextRange.BMP, QueueMariaDB.textRange("utf8mb3"));
        assertEquals(SQLQueueDatabase.TextRange.BMP, QueueMariaDB.textRange("utf8"));
        assertEquals(SQLQueueDatabase.TextRange.ASCII, QueueMariaDB.textRange("latin1"));
    }
}
