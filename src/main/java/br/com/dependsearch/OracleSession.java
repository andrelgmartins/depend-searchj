package br.com.dependsearch;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

final class OracleSession implements AutoCloseable {
    private static final int HEARTBEAT_TIMEOUT_MS = 5000;
    private final Connection connection;
    private final String label;
    private final long intervalNanos;
    private final ReentrantLock lock = new ReentrantLock();
    private final ScheduledExecutorService scheduler;
    private long lastActivity = System.nanoTime();
    private boolean snapshotActive;
    private SQLException failure;

    OracleSession(Connection connection, String label, int heartbeatSeconds) {
        this.connection = connection;
        this.label = label;
        intervalNanos = TimeUnit.SECONDS.toNanos(heartbeatSeconds);
        if (heartbeatSeconds == 0) {
            scheduler = null;
        } else {
            scheduler = Executors.newSingleThreadScheduledExecutor(
                    task ->
                            Thread.ofPlatform().daemon().name("oracle-heartbeat-" + label).unstarted(task));
        }
        if (scheduler != null) {
            scheduler.scheduleWithFixedDelay(this::heartbeatIfIdle, 1, 1, TimeUnit.SECONDS);
        }
    }

    final class Activity implements AutoCloseable {
        private final boolean track;

        private Activity(boolean track) {
            this.track = track;
        }

        Connection connection() {
            return connection;
        }

        @Override
        public void close() {
            if (track) {
                lastActivity = System.nanoTime();
            }
            lock.unlock();
        }
    }

    Activity use() throws SQLException {
        return acquire(true);
    }

    Activity fetch() throws SQLException {
        // A fetch can be satisfied by prefetch without any traffic to the server.
        return acquire(false);
    }

    Activity cleanup() {
        lock.lock();
        return new Activity(false);
    }

    private Activity acquire(boolean track) throws SQLException {
        lock.lock();
        if (failure != null) {
            lock.unlock();
            throw new SQLException(failure.getMessage(), failure.getSQLState(), failure.getErrorCode(), failure);
        }
        return new Activity(track);
    }

    interface Snapshot extends AutoCloseable {
        @Override
        void close() throws SQLException;
    }

    Snapshot snapshot() throws SQLException {
        try (var ignored = use()) {
            try {
                Oracle.startSnapshot(connection);
            } catch (SQLException error) {
                try {
                    connection.rollback();
                } catch (SQLException cleanupError) {
                    error.addSuppressed(cleanupError);
                }
                throw error;
            }
            snapshotActive = true;
        }
        return this::endSnapshot;
    }

    private void endSnapshot() throws SQLException {
        try (var ignored = use()) {
            try {
                connection.rollback();
            } finally {
                snapshotActive = false;
            }
        }
    }

    private void heartbeatIfIdle() {
        if (!lock.tryLock()) {
            return;
        }
        try {
            if (scheduler.isShutdown() || failure != null || System.nanoTime() - lastActivity < intervalNanos) {
                return;
            }
            try (var timeout = heartbeatNetworkTimeout(); var query = connection.createStatement()) {
                query.setQueryTimeout(HEARTBEAT_TIMEOUT_MS / 1000);
                try (var rows = query.executeQuery("SELECT 1 FROM DUAL")) {
                    rows.next();
                }
                if (!snapshotActive && !connection.getAutoCommit()) {
                    connection.rollback();
                }
            }
            lastActivity = System.nanoTime();
        } catch (SQLException error) {
            String message = "HEARTBEAT_FALHOU conexão=" + label + " código=" + error.getErrorCode()
                    + ": " + error.getMessage();
            failure = new SQLException(message, error.getSQLState(), error.getErrorCode(), error);
            System.err.println(message);
            scheduler.shutdown();
        } finally {
            lock.unlock();
        }
    }

    private Snapshot heartbeatNetworkTimeout() throws SQLException {
        try {
            int previous = connection.getNetworkTimeout();
            if (previous > 0 && previous <= HEARTBEAT_TIMEOUT_MS) {
                return () -> {
                };
            }
            connection.setNetworkTimeout(Runnable::run, HEARTBEAT_TIMEOUT_MS);
            return () -> {
                if (!connection.isClosed()) {
                    connection.setNetworkTimeout(Runnable::run, previous);
                }
            };
        } catch (SQLFeatureNotSupportedException unsupported) {
            // OCI uses the statement timeout when the JDBC network timeout is unavailable.
            return () -> {
            };
        }
    }

    @Override
    public void close() throws SQLException {
        if (scheduler != null) {
            scheduler.shutdown();
        }
        try (var ignored = cleanup()) {
            connection.close();
        }
    }
}
