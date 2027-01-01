/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * A real {@link DataSource} whose prepared statements call a hook around
 * {@code executeUpdate}, for what another node or a lost connection does there.
 */
final class HookedDataSource {

    /** Given the statement's SQL. */
    interface Hook {
        void run(String sql) throws SQLException;
    }

    private static final Hook NOTHING = sql -> {
    };

    private HookedDataSource() {
    }

    static DataSource beforeUpdate(DataSource real, Hook hook) {
        return hooked(real, hook, NOTHING);
    }

    static DataSource afterUpdate(DataSource real, Hook hook) {
        return hooked(real, NOTHING, hook);
    }

    private static DataSource hooked(DataSource real, Hook before, Hook after) {
        return proxy(DataSource.class, real, (name, args, result) -> name.equals("getConnection")
                ? proxy(Connection.class, result.get(), (call, callArgs, statement) -> call.equals("prepareStatement")
                        ? statement((PreparedStatement) statement.get(), (String) callArgs[0], before, after)
                        : statement.get())
                : result.get());
    }

    private static PreparedStatement statement(PreparedStatement real, String sql, Hook before, Hook after) {
        return proxy(PreparedStatement.class, real, (name, args, result) -> {
            if (!name.equals("executeUpdate")) {
                return result.get();
            }
            before.run(sql);
            Object count = result.get();
            after.run(sql);
            return count;
        });
    }

    private interface RealCall {
        Object get() throws Throwable;
    }

    private interface Around {
        Object call(String method, Object[] args, RealCall real) throws Throwable;
    }

    private static <T> T proxy(Class<T> type, Object real, Around around) {
        return type.cast(Proxy.newProxyInstance(HookedDataSource.class.getClassLoader(), new Class<?>[]{type},
                (self, method, args) -> around.call(method.getName(), args, () -> {
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                })));
    }
}
