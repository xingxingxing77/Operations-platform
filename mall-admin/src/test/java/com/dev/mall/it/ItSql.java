package com.dev.mall.it;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 集成测试夹具用的裸 JDBC 小工具（F-P2c）：走 {@link AdminItMiddleware#connect()}，
 * 不经过被测代码的数据访问路径 —— 否则"代码坏了"与"夹具坏了"会互相顶罪。
 *
 * <p>只收<b>实现完全相同</b>的那几组：各测试类里保留原方法名、转调这里，调用点不动。
 * 不同实现的同名方法（例如返回字符串的 {@code scalar}）不并进来。
 */
final class ItSql {

    private ItSql() {
    }

    /** 执行若干条写语句（夹具用）。 */
    static void update(String... sqls) {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.executeUpdate(sql);
            }
        } catch (Exception e) {
            throw new IllegalStateException("夹具写失败: " + e.getMessage(), e);
        }
    }

    /** 用容器 root 执行夹具 DDL（建/删触发器要 SUPER；业务账号 mall_it 没有）。 */
    static void executeAsRoot(String... sqls) {
        try (Connection c = java.sql.DriverManager.getConnection(
                AdminItMiddleware.jdbcUrl(), "root", AdminItMiddleware.password());
             Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.execute(sql);
            }
        } catch (Exception e) {
            throw new IllegalStateException("root 夹具 DDL 失败: " + e.getMessage(), e);
        }
    }

    /** 查一个整数；没有行时返回 -1（探针用法）。 */
    static long scalarLongOrMinusOne(String sql) {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1L;
        } catch (Exception e) {
            throw new IllegalStateException("探针查询失败: " + sql, e);
        }
    }

    /** 数行数（回读断言用）。 */
    static long count(String sql) {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("回读失败: " + e.getMessage(), e);
        }
    }

    /** 数正则命中次数。 */
    static int countMatches(Pattern p, String text) {
        int n = 0;
        Matcher m = p.matcher(text);
        while (m.find()) {
            n++;
        }
        return n;
    }
}
