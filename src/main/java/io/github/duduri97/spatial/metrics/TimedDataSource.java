package io.github.duduri97.spatial.metrics;

import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;

/** Measures how long a request waits for a connection and how long it keeps it. */
class TimedDataSource extends DelegatingDataSource {

    TimedDataSource(DataSource target) {
        super(target);
    }

    @Override
    public Connection getConnection() throws SQLException {
        RequestTiming timing = RequestTiming.current();
        if (timing == null) {
            return super.getConnection();
        }
        long askedAt = System.nanoTime();
        Connection connection;
        try {
            connection = super.getConnection();
        } finally {
            timing.waited(System.nanoTime() - askedAt);
        }
        return timed(connection, timing);
    }

    private static Connection timed(Connection connection, RequestTiming timing) {
        long takenAt = System.nanoTime();
        boolean[] returned = {false};
        return (Connection) Proxy.newProxyInstance(TimedDataSource.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    try {
                        return method.invoke(connection, args);
                    } catch (InvocationTargetException ex) {
                        throw ex.getCause();
                    } finally {
                        if (!returned[0] && "close".equals(method.getName())) {
                            returned[0] = true;
                            timing.held(System.nanoTime() - takenAt);
                        }
                    }
                });
    }
}
