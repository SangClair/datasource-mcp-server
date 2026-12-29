package com.dameng.mcp.adapter;

import com.alibaba.druid.pool.DruidDataSource;
import com.dameng.mcp.config.DataSourceProperties.DataSourceItem;

import java.sql.SQLException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.util.Locale;

/** Druid 1.2.23 uses one creator thread per pool. Only retry physical opens, never SQL. */
final class RecoveringDataSource extends DruidDataSource {
    private volatile boolean authenticationBlocked;

    RecoveringDataSource(DataSourceItem config) {
        if (config.getConnectionErrorRetryAttempts() < 0 || config.getTimeBetweenConnectErrorMillis() <= 0) {
            throw new IllegalArgumentException("连接重试次数不能为负，重试间隔必须大于零");
        }
        setConnectionErrorRetryAttempts(config.getConnectionErrorRetryAttempts());
        setTimeBetweenConnectErrorMillis(config.getTimeBetweenConnectErrorMillis());
        setBreakAfterAcquireFailure(config.isBreakAfterAcquireFailure());
        setFailFast(true);
    }

    boolean authenticationBlocked() {
        return authenticationBlocked;
    }

    @Override
    public PhysicalConnectionInfo createPhysicalConnection() throws SQLException {
        if (authenticationBlocked) {
            throw new SQLInvalidAuthorizationSpecException("认证失败，已停止建连，请核对数据源配置", "28000");
        }
        try {
            return super.createPhysicalConnection();
        } catch (SQLException | RuntimeException ex) {
            if (isAuthenticationFailure(ex)) {
                // Druid checks these fields immediately in the creator's SQLException handler.
                // Throwing RuntimeException there would instead spin without any backoff.
                authenticationBlocked = true;
                setConnectionErrorRetryAttempts(0);
                setBreakAfterAcquireFailure(true);
            }
            if (ex instanceof SQLException sql) throw sql;
            throw new SQLException("JDBC 物理连接创建失败", ex);
        }
    }

    static boolean isAuthenticationFailure(Throwable cause) {
        // Drivers may use nextException instead of a nested cause.
        var pending = new java.util.ArrayDeque<Throwable>();
        if (cause != null) pending.add(cause);
        for (int i = 0; !pending.isEmpty() && i < 32; i++) {
            cause = pending.remove();
            if (cause.getCause() != null) pending.add(cause.getCause());
            if (cause instanceof SQLInvalidAuthorizationSpecException) return true;
            if (cause instanceof SQLException sql) {
                if (sql.getNextException() != null) pending.add(sql.getNextException());
                if (sql.getSQLState() != null && sql.getSQLState().startsWith("28")) return true;
                switch (sql.getErrorCode()) {
                    case -2501, -2502, 1017, 28000, 28001, 1045, 3118 -> { return true; }
                }
            }
            String message = String.valueOf(cause.getMessage()).toLowerCase(Locale.ROOT);
            if (message.contains("用户名或密码") || message.contains("账号或密码") || message.contains("认证失败")
                    || message.contains("密码错误") || message.contains("密码已过期") || message.contains("用户被锁定") || message.contains("账户锁定") || message.contains("账号锁定")
                    || message.contains("authentication failed") || message.contains("access denied for user")
                    || message.contains("invalid username/password") || message.contains("account is locked")) return true;
        }
        return false;
    }
}
