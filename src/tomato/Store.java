package tomato;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Keeps a snapshot of the state in one Postgres row. Without DATABASE_URL the app is memory only. */
final class Store {
    private static byte[] last;

    static void start(Core core, Map<String, String[]> users) {
        String url = System.getenv("DATABASE_URL");
        if (url == null || url.isBlank()) return;
        try (var db = DriverManager.getConnection(url); var sql = db.createStatement()) {
            sql.execute("create table if not exists snapshot (id int primary key, data bytea not null)");
            var row = sql.executeQuery("select data from snapshot where id = 1");
            if (row.next()) core.load(row.getBytes(1), users);
        } catch (Exception e) {
            throw new IllegalStateException("Could not restore state", e);   // never start empty over saved data
        }
        Runnable save = () -> save(url, core, users);
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay(save, 1, 1, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(save));
    }

    private static synchronized void save(String url, Core core, Map<String, String[]> users) {
        try {
            byte[] data = core.save(users);
            if (Arrays.equals(data, last)) return;
            try (var db = DriverManager.getConnection(url);
                 var sql = db.prepareStatement("insert into snapshot values (1, ?) on conflict (id) do update set data = excluded.data")) {
                sql.setBytes(1, data);
                sql.executeUpdate();
                last = data;
            }
        } catch (Exception e) {
            System.err.println("Snapshot failed: " + e);
        }
    }
}
