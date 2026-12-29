package com.dameng.mcp.adapter;

import com.dameng.mcp.config.DataSourceProperties.DataSourceItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.SocketException;
import java.sql.*;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Timeout(15)
class RecoveringDataSourceTest {
    private final AtomicInteger opens = new AtomicInteger();
    private final AtomicReference<SQLException> failure = new AtomicReference<>();
    private final SQLException offline = new SQLException("communication error", "08001",
            new SocketException("网络不可达"));

    // Real Druid creator, wait queue and validation. Only the JDBC transport is controlled.
    private RecoveringDataSource pool(boolean async) throws Exception {
        Driver driver = mock(Driver.class);
        when(driver.connect(anyString(), any())).thenAnswer(invocation -> {
            opens.incrementAndGet();
            SQLException error = failure.get();
            if (error != null) throw error;
            return DriverManager.getConnection("jdbc:h2:mem:recovery");
        });
        var config = new DataSourceItem();
        assertThat(config.isBreakAfterAcquireFailure()).isFalse();
        assertThat(config.getTimeBetweenConnectErrorMillis()).isEqualTo(30000);
        config.setTimeBetweenConnectErrorMillis(100);
        var pool = new RecoveringDataSource(config);
        pool.setUrl("jdbc:h2:mem:recovery");
        pool.setDriver(driver);
        pool.setInitialSize(1);
        pool.setMaxActive(2);
        pool.setMinIdle(0);
        pool.setMaxWait(2000);
        pool.setValidationQuery("SELECT 1");
        pool.setAsyncInit(async);
        pool.init();
        return pool;
    }

    private void assertRecovers(RecoveringDataSource pool) throws Exception {
        await().atMost(Duration.ofSeconds(4)).until(() -> pool.isFailContinuous() && opens.get() >= 5);
        assertThatThrownBy(pool::getConnection).isInstanceOf(SQLException.class);
        failure.set(null);
        await().atMost(Duration.ofSeconds(4)).until(() -> !pool.isFailContinuous() && pool.getPoolingCount() > 0);
        try (var connection = pool.getConnection(); var stmt = connection.createStatement();
             var rows = stmt.executeQuery("SELECT 1")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isOne();
        }
    }

    @Test void runtimeOutageRecoversTwiceOnSamePool() throws Exception {
        try (var pool = pool(false)) {
            for (int i = 0; i < 2; i++) {
                try (var held = pool.getConnection()) {
                    failure.set(offline);
                    assertThatThrownBy(pool::getConnection).isInstanceOf(SQLException.class);
                    assertRecovers(pool);
                    held.setAutoCommit(true);
                }
                pool.shrink(false);
            }
        }
    }

    @Test void offlineStartupAndShutdownDuringBackoff() throws Exception {
        failure.set(offline);
        try (var pool = pool(true)) {
            var registry = new DataSourceRegistry();
            var config = new DataSourceItem();
            config.setType("dameng");
            registry.register("test", mock(DatabaseAdapter.class), pool, config);
            await().atMost(Duration.ofSeconds(4)).until(pool::isFailContinuous);
            assertThat(registry.listDataSources().get(0).getError()).contains("后台重试");
            assertRecovers(pool);
            assertThat(registry.listDataSources().get(0).isAvailable()).isTrue();
        }
        failure.set(offline);
        try (var pool = pool(true)) {
            await().atMost(Duration.ofSeconds(4)).until(pool::isFailContinuous);
        }
        int stopped = opens.get();
        await().during(Duration.ofMillis(350)).atMost(Duration.ofSeconds(2)).until(() -> opens.get() == stopped);
    }

    @Test void authenticationFailureStopsDriverCallsEvenWithNewBorrowers() throws Exception {
        failure.set(new SQLException("wrapper",new SQLException("用户名或密码错误", "HY000", -2501)));
        try (var pool = pool(true)) {
            await().atMost(Duration.ofSeconds(4)).until(pool::authenticationBlocked);
            for (int i = 0; i < 4; i++) assertThatThrownBy(pool::getConnection).isInstanceOf(SQLException.class);
            assertThat(opens.get()).isOne();
            assertThat(pool.isFailContinuous()).isTrue();
        }
        assertThat(RecoveringDataSource.isAuthenticationFailure(new SQLException("invalid","28000"))).isTrue();
        assertThat(RecoveringDataSource.isAuthenticationFailure(new SQLException("ORA-01017",null,1017))).isTrue();
        var chained = new SQLException("connection failed");
        chained.setNextException(new SQLException("login", "HY000", 1045));
        assertThat(RecoveringDataSource.isAuthenticationFailure(chained)).isTrue();
        assertThat(RecoveringDataSource.isAuthenticationFailure(offline)).isFalse();
    }

    @Test void invalidIntervalCannotCauseTightLoop() {
        var config = new DataSourceItem();
        config.setTimeBetweenConnectErrorMillis(0);
        assertThatThrownBy(() -> new RecoveringDataSource(config)).isInstanceOf(IllegalArgumentException.class);
    }
}
