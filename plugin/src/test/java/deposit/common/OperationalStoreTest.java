package deposit.common;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

    @Test void sqliteWriteWaitsPastFormerDeadline(@TempDir Path directory) throws Exception {
        String url = "jdbc:sqlite:" + directory.resolve("busy.sqlite");
        var writing = new CountDownLatch(1);
        try (var writer = DriverManager.getConnection(url);
             var setup = writer.createStatement();
             var workers = Executors.newSingleThreadExecutor()) {
            setup.execute("CREATE TABLE sample (value INTEGER)");
            writer.setAutoCommit(false);
            setup.executeUpdate("INSERT INTO sample VALUES (1)");
            try {
                var waiting = workers.submit(() -> {
                    try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
                        OperationalStore.waitForBusy(connection);
                        writing.countDown();
                        return statement.executeUpdate("INSERT INTO sample VALUES (2)");
                    }
                });
                assertTrue(writing.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> waiting.get(1200, TimeUnit.MILLISECONDS));
                writer.commit();
                assertEquals(1, waiting.get(5, TimeUnit.SECONDS));
            } finally {
                writer.rollback();
            }
        }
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
