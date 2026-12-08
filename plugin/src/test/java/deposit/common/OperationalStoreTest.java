package deposit.common;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

class OperationalStoreTest {
    @Test void busyWriterOpenCanRecover() throws SQLException {
        var attempts = new AtomicInteger();
        try (var connection = OperationalStore.openWriter(() -> {
            if (attempts.incrementAndGet() < 5)
                throw new SQLiteException("Connection busy", SQLiteErrorCode.SQLITE_BUSY_RECOVERY);
            return DriverManager.getConnection("jdbc:sqlite::memory:");
        })) {
            assertFalse(connection.isClosed());
        }
        assertEquals(5, attempts.get());
    }

    @Test void persistentBusyStopsAtConfiguredDeadline() {
        var attempts = new AtomicInteger();
        var busy = new SQLiteException("Connection busy", SQLiteErrorCode.SQLITE_BUSY);
        assertSame(busy, assertThrows(SQLiteException.class, () -> OperationalStore.openWriter(() -> {
            attempts.incrementAndGet();
            throw busy;
        },0)));
        assertEquals(1, attempts.get());
    }

    @Test void otherErrorsArePropagatedImmediately() {
        var attempts = new AtomicInteger();
        var locked = new SQLiteException("Connection locked", SQLiteErrorCode.SQLITE_LOCKED);
        assertSame(locked, assertThrows(SQLiteException.class, () -> OperationalStore.openWriter(() -> {
            attempts.incrementAndGet();
            throw locked;
        })));
        assertEquals(1, attempts.get());
    }

    @Test void interruptionStopsRetryAndPreservesInterruptFlag() {
        var attempts = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            var failure = assertThrows(SQLException.class, () -> OperationalStore.openWriter(() -> {
                attempts.incrementAndGet();
                throw new SQLiteException("Connection busy", SQLiteErrorCode.SQLITE_BUSY);
            }));
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1, attempts.get());
        } finally {
            Thread.interrupted();
        }
    }
}
