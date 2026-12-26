package tomato;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Postgres persistence. Core calls write() inside its lock, so rows are committed in the order they changed. */
final class Store {
    private static final String[] SCHEMA = {
        "create table if not exists users (email text primary key, id text not null, role text not null, salt text not null, hash text not null)",
        "create table if not exists restaurants (id text primary key, lat float8 not null, lng float8 not null)",
        "create table if not exists riders (id text primary key, capacity int not null, lat float8, lng float8, last_ping bigint)",
        "create table if not exists orders (id text primary key, customer_id text not null, restaurant_id text not null, rider_id text,"
                + " status text not null, total float8 not null, lat float8, lng float8, paid boolean not null, created_at bigint, changed_at bigint)",
        "create table if not exists offers (id text primary key, order_id text not null references orders, rider_id text not null,"
                + " status text not null, expires_at bigint not null)",
        "create unique index if not exists one_live_offer on offers (order_id) where status in ('pending','accepted')",
        "create table if not exists idempotency (key text primary key, body_hash text not null, order_id text not null)",
        "create table if not exists payment_events (id text primary key)"};

    private final String url;
    private Connection db;

    private Store(String url) { this.url = url; }

    static void start(Core core, Map<String, String[]> users) {
        String url = System.getenv("DATABASE_URL");
        if (url == null || url.isBlank()) return;
        var store = new Store(url);
        try {
            try (var s = store.connection().createStatement()) { for (String ddl : SCHEMA) s.execute(ddl); }
            store.db.commit();
            store.load(core, users);
        } catch (Exception e) {
            throw new IllegalStateException("Could not restore state", e);   // never start empty over saved data
        }
        core.store = store;
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay(core::flushLocations, 5, 5, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(core::flushLocations));
    }

    private Connection connection() throws SQLException {
        if (db == null || !db.isValid(2)) {       // hosted databases drop idle connections
            db = DriverManager.getConnection(url);
            db.setAutoCommit(false);
        }
        return db;
    }

    private void run(String sql, Object... values) throws SQLException {
        try (var s = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            s.executeUpdate();
        }
    }

    synchronized void user(String email, String[] u) {
        try {
            connection();
            run("insert into users values (?,?,?,?,?) on conflict (email) do update set id=excluded.id, role=excluded.role, salt=excluded.salt, hash=excluded.hash", email, u[0], u[1], u[2], u[3]);
            db.commit();
        } catch (SQLException e) { die(e); }
    }

    synchronized void write(Collection<Object> rows) {
        try {
            connection();
            for (Object row : rows) {
                if (row instanceof Core.Order o)
                    run("insert into orders values (?,?,?,?,?,?,?,?,?,?,?) on conflict (id) do update set rider_id=excluded.rider_id,"
                            + " status=excluded.status, paid=excluded.paid, changed_at=excluded.changed_at",
                            o.id, o.customerId, o.restaurantId, o.riderId, o.status, o.total, o.lat, o.lng, o.paid, o.createdAt, o.changedAt);
                else if (row instanceof Core.Offer f)
                    run("insert into offers values (?,?,?,?,?) on conflict (id) do update set status=excluded.status",
                            f.id, f.orderId, f.riderId, f.status, f.expiresAt);
                else if (row instanceof Core.Rider r)
                    run("insert into riders values (?,?,?,?,?) on conflict (id) do update set lat=excluded.lat, lng=excluded.lng,"
                            + " last_ping=excluded.last_ping", r.id, r.capacity, r.lat, r.lng, r.lastPing);
                else if (row instanceof Core.Restaurant r)
                    run("insert into restaurants values (?,?,?) on conflict do nothing", r.id, r.lat, r.lng);
                else if (row instanceof Core.Idem i)
                    run("insert into idempotency values (?,?,?)", i.key(), i.bodyHash(), i.orderId());
                else if (row instanceof Core.Event e)
                    run("insert into payment_events values (?)", e.id());
            }
            db.commit();
        } catch (SQLException e) { die(e); }
    }

    /** Memory is now ahead of the database: stop, and let the host restart us from saved rows. */
    private static void die(SQLException e) {
        System.err.println("Database write failed: " + e);
        Runtime.getRuntime().halt(1);
    }

    private interface Row { void read(ResultSet r) throws SQLException; }
    private void each(String sql, Row row) throws SQLException {
        try (var s = db.createStatement(); var r = s.executeQuery(sql)) { while (r.next()) row.read(r); }
    }

    private void load(Core core, Map<String, String[]> users) throws SQLException {
        each("select * from users", r -> users.put(r.getString(1), new String[] {r.getString(2), r.getString(3), r.getString(4), r.getString(5)}));
        each("select * from restaurants", r -> core.addRestaurant(r.getString(1), r.getDouble(2), r.getDouble(3)));
        each("select * from riders", r -> {
            core.addRider(r.getString(1), r.getInt(2));
            if (r.getLong(5) == 0) return;
            core.ping(r.getString(1), r.getDouble(3), r.getDouble(4));
            core.riders.get(r.getString(1)).lastPing = r.getLong(5);
        });
        each("select * from orders order by created_at", r -> {
            var o = new Core.Order();
            o.id = r.getString("id"); o.customerId = r.getString("customer_id"); o.restaurantId = r.getString("restaurant_id");
            o.riderId = r.getString("rider_id"); o.status = r.getString("status"); o.total = r.getDouble("total");
            o.lat = r.getDouble("lat"); o.lng = r.getDouble("lng"); o.paid = r.getBoolean("paid");
            o.createdAt = r.getLong("created_at"); o.changedAt = r.getLong("changed_at");
            core.orders.put(o.id, o);
            if (o.status.equals("READY")) core.open.add(o);
            if (o.riderId != null && !Core.closed(o)) {
                core.riders.get(o.riderId).load++;
                core.active.computeIfAbsent(o.riderId, k -> new ArrayList<>()).add(o);
            }
        });
        each("select * from offers", r -> {
            var f = new Core.Offer();
            f.id = r.getString(1); f.orderId = r.getString(2); f.riderId = r.getString(3);
            f.status = r.getString(4); f.expiresAt = r.getLong(5);
            core.offers.put(f.id, f);
            if (f.status.equals("pending")) { core.orders.get(f.orderId).offer = f; core.riders.get(f.riderId).load++; }
        });
        each("select * from idempotency", r -> core.idempotency.put(r.getString(1), new String[] {r.getString(2), r.getString(3)}));
        each("select * from payment_events", r -> core.events.add(r.getString(1)));
        db.commit();
    }
}
