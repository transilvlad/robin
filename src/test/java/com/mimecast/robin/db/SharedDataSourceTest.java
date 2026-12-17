package com.mimecast.robin.db;

import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class SharedDataSourceTest {

    private static HikariConfig config(String jdbcUrl, long connectionTimeoutMillis, int socketTimeoutSeconds) {
        return SharedDataSource.poolConfig("test", jdbcUrl, "robin", "", 8, connectionTimeoutMillis, 1,
                socketTimeoutSeconds);
    }

    @Test
    void socketTimeoutFollowsTheDriverUnit() {
        assertEquals("60", config("jdbc:postgresql://db:5432/robin", 5000, 60)
                .getDataSourceProperties().getProperty("socketTimeout"));
        assertEquals("60000", config("jdbc:mariadb://db:3306/robin", 5000, 60)
                .getDataSourceProperties().getProperty("socketTimeout"));
        assertEquals("60000", config("jdbc:mysql://db:3306/robin", 5000, 60)
                .getDataSourceProperties().getProperty("socketTimeout"));
    }

    @Test
    void noSocketTimeoutWhenOffOrForAnUnknownDriver() {
        assertFalse(config("jdbc:postgresql://db:5432/robin", 5000, 0)
                .getDataSourceProperties().containsKey("socketTimeout"));
        assertFalse(config("jdbc:sqlite:robin.db", 5000, 60)
                .getDataSourceProperties().containsKey("socketTimeout"));
    }

    @Test
    void poolsKeepOneIdleConnectionAndGrowToTheirSize() {
        var config = SharedDataSource.poolConfig("Pool", "jdbc:postgresql://db:5432/robin", "robin", "robin",
                12, 5000, 1, 60);
        assertEquals(12, config.getMaximumPoolSize());
        assertEquals(1, config.getMinimumIdle());
    }

    @Test
    void connectionWaitFollowsTheSettingWithAFloor() {
        assertEquals(5000, config("jdbc:postgresql://db:5432/robin", 5000, 60).getConnectionTimeout());
        assertEquals(250, config("jdbc:postgresql://db:5432/robin", 0, 60).getConnectionTimeout(),
                "Hikari refuses less than 250 ms");
    }
}
