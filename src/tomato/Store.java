package tomato;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Postgres persistence. Core queues row snapshots under its lock; one writer thread commits them in the same order, in batches. */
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
        Thread.ofPlatform().name("db-writer").daemon().start(store::writerLoop);
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay(core::flushLocations, 5, 5, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { core.flushLocations(); store.awaitCommitted(); }));
    }

    private Connection connection() throws SQLException {
        if (db == null || !db.isValid(2)) {       // hosted databases drop idle connections
            db = DriverManager.getConnection(url);
            db.setAutoCommit(false);
        }
        return db;
    }

    /** Test hook: simulate a far-away database (-Ddb.delay.ms=50). */
    private static void lag() { long d = Long.getLong("db.delay.ms", 0); if (d > 0) try { Thread.sleep(d); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }

    /** A snapshot of one row, taken under Core's lock so later changes cannot leak into it. */
    private record Row(char kind, Object[] values) {}
    private static final Map<Character, String> SQL = Map.of(
        'u', "insert into users values (?,?,?,?,?) on conflict (email) do update set id=excluded.id, role=excluded.role, salt=excluded.salt, hash=excluded.hash",
        'o', "insert into orders values (?,?,?,?,?,?,?,?,?,?,?) on conflict (id) do update set rider_id=excluded.rider_id,"
                + " status=excluded.status, paid=excluded.paid, changed_at=excluded.changed_at",
        'f', "insert into offers values (?,?,?,?,?) on conflict (id) do update set status=excluded.status",
        'r', "insert into riders values (?,?,?,?,?) on conflict (id) do update set lat=excluded.lat, lng=excluded.lng, last_ping=excluded.last_ping",
        's', "insert into restaurants values (?,?,?) on conflict do nothing",
        'i', "insert into idempotency values (?,?,?) on conflict do nothing",
        'e', "insert into payment_events values (?) on conflict do nothing");
    private final BlockingQueue<Row> queue = new LinkedBlockingQueue<>();
    private final java.util.concurrent.atomic.AtomicLong queued = new java.util.concurrent.atomic.AtomicLong(), written = new java.util.concurrent.atomic.AtomicLong();

    void user(String email, String[] u) { queued.incrementAndGet(); queue.add(new Row('u', new Object[] {email, u[0], u[1], u[2], u[3]})); }

    /** Queues snapshots of the changed rows. Called under Core's lock, so it never waits for the database. */
    void write(Collection<Object> rows) {
        for (Object row : rows) {
            Row r;
            if (row instanceof Core.Order o) r = new Row('o', new Object[] {o.id, o.customerId, o.restaurantId, o.riderId, o.status, o.total, o.lat, o.lng, o.paid, o.createdAt, o.changedAt});
            else if (row instanceof Core.Offer f) r = new Row('f', new Object[] {f.id, f.orderId, f.riderId, f.status, f.expiresAt});
            else if (row instanceof Core.Rider d) r = new Row('r', new Object[] {d.id, d.capacity, d.lat, d.lng, d.lastPing});
            else if (row instanceof Core.Restaurant d) r = new Row('s', new Object[] {d.id, d.lat, d.lng});
            else if (row instanceof Core.Idem i) r = new Row('i', new Object[] {i.key(), i.bodyHash(), i.orderId()});
            else if (row instanceof Core.Event e) r = new Row('e', new Object[] {e.id()});
            else continue;
            queued.incrementAndGet();
            queue.add(r);
        }
    }

    /** The writer thread: takes everything queued, writes it in one transaction, repeats. */
    private void writerLoop() {
        var batch = new ArrayList<Row>();
        while (true) {
            try {
                batch.add(queue.take());
                queue.drainTo(batch, 500);
                batch.sort(Comparator.comparingInt((Row r) -> "usrofie".indexOf(r.kind())));   // stable sort, parents before children
                connection();
                for (int i = 0; i < batch.size(); ) {          // each run of same-kind rows is one round trip
                    char kind = batch.get(i).kind();
                    try (var ps = db.prepareStatement(SQL.get(kind))) {
                        for (; i < batch.size() && batch.get(i).kind() == kind; i++) {
                            Object[] v = batch.get(i).values();
                            for (int n = 0; n < v.length; n++) ps.setObject(n + 1, v[n]);
                            ps.addBatch();
                        }
                        lag();
                        ps.executeBatch();
                    }
                }
                lag();
                db.commit();
                synchronized (written) { written.addAndGet(batch.size()); written.notifyAll(); }
                batch.clear();
            } catch (SQLException e) { die(e); }
            catch (InterruptedException e) { return; }
        }
    }

    /** Waits (outside any lock) until everything queued so far is committed, so money and order creation are durable before the reply. */
    void awaitCommitted() {
        long target = queued.get();
        synchronized (written) {
            long end = System.currentTimeMillis() + 8000;
            while (written.get() < target && System.currentTimeMillis() < end) {
                try { written.wait(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            }
        }
        if (written.get() < target) System.err.println("Warning: database is slow, replying before the commit finished");
    }

    /** Memory is now ahead of the database: stop, and let the host restart us from saved rows. */
    private static void die(SQLException e) {
        System.err.println("Database write failed: " + e);
        Runtime.getRuntime().halt(1);
    }

    private interface Reader { void read(ResultSet r) throws SQLException; }
    private void each(String sql, Reader row) throws SQLException {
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