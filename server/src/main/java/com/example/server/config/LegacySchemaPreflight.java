package com.example.server.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.stereotype.Component;

/**
 * V2/V3 are immutable on installed systems. Prepare only their missing columns before execution.
 */
@Component
public final class LegacySchemaPreflight implements Callback {
  public boolean supports(Event e, Context c) {
    return e == Event.BEFORE_MIGRATE || e == Event.BEFORE_BASELINE;
  }

  public boolean canHandleInTransaction(Event e, Context c) {
    return false;
  }

  public String getCallbackName() {
    return "legacy-media-schema";
  }

  public void handle(Event e, Context c) {
    prepare(c.getConnection());
  }

  public static void prepare(Connection connection) {
    try (var st = connection.createStatement()) {
      if (!exists(st, "media_files")
          && !exists(st, "users")
          && !exists(st, "failed_analysis_tasks")) {
        try (var r =
            st.executeQuery(
                "select count(*) from information_schema.tables where table_schema=database() and table_name <> 'flyway_schema_history'")) {
          if (r.next() && r.getInt(1) > 0)
            throw new IllegalStateException("Unrecognized non-empty database. Verify DB_URL.");
        }
        return;
      }
      if (!exists(st, "media_files") || !exists(st, "users"))
        throw new IllegalStateException("Incomplete legacy schema. Verify DB_URL.");
      require(st, "users", "username", "varchar(32)", false, null);
      require(st, "media_files", "user_id", "bigint", false, null);
      check(
          st,
          "media_files",
          "content_hash",
          "varchar(64)",
          true,
          null,
          "ALTER TABLE media_files ADD COLUMN content_hash VARCHAR(64) NULL, ALGORITHM=INSTANT");
      if (exists(st, "failed_analysis_tasks"))
        check(
            st,
            "failed_analysis_tasks",
            "mode",
            "varchar(32)",
            false,
            "GENERAL",
            "ALTER TABLE failed_analysis_tasks ADD COLUMN mode VARCHAR(32) NOT NULL DEFAULT 'GENERAL', ALGORITHM=INSTANT");
    } catch (SQLException ex) {
      throw new IllegalStateException("Legacy database preflight failed", ex);
    }
  }

  private static boolean exists(Statement st, String table) throws SQLException {
    try (var r =
        st.executeQuery(
            "SELECT 1 FROM information_schema.tables WHERE table_schema=database() AND table_name='"
                + table
                + "'")) {
      return r.next();
    }
  }

  private static void require(
      Statement st, String table, String name, String type, boolean nullable, String def)
      throws SQLException {
    check(st, table, name, type, nullable, def, null);
  }

  private static void check(
      Statement st,
      String table,
      String name,
      String type,
      boolean nullable,
      String def,
      String ddl)
      throws SQLException {
    try (var r =
        st.executeQuery(
            "select column_type,is_nullable,column_default from information_schema.columns where table_schema=database() and table_name='"
                + table
                + "' and column_name='"
                + name
                + "'")) {
      if (r.next()) {
        if (type.equalsIgnoreCase(r.getString(1))
            && nullable == "YES".equals(r.getString(2))
            && java.util.Objects.equals(def, r.getString(3))) return;
        throw new IllegalStateException(
            "Verify definition of "
                + table
                + "."
                + name
                + ", expected "
                + type
                + " nullable="
                + nullable
                + " default="
                + def);
      }
    }
    if (ddl == null)
      throw new IllegalStateException("Missing required column " + table + "." + name);
    st.execute(ddl);
  }
}
