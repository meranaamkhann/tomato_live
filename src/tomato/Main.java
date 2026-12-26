package tomato;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

public final class Main {
    static final Core core = new Core();
    static final Map<String, String[]> users = new ConcurrentHashMap<>();   // email -> {id, role, salt, hash}
    static final String WEBHOOK = env("WEBHOOK_SECRET", null);
    static final boolean EVAL = env("EVAL_ENABLED", "false").equals("true");
    static final Auth auth = new Auth(env("JWT_SECRET", null));

    static String env(String name, String fallback) {
        String v = System.getenv(name);
        if (v != null && !v.isBlank()) return v;
        if (fallback == null) throw new IllegalStateException("Set environment variable " + name);
        return fallback;
    }

    public static void main(String[] args) throws IOException {
        Store.start(core, users);
        String admin = System.getenv("ADMIN_PASSWORD");
        if (admin != null && !admin.isBlank() && !users.containsKey("admin@tomato.local")) createUser("admin@tomato.local", admin, "admin", "adm_1");
        String demo = System.getenv("DEMO_PASSWORD");   // test logins that survive restarts
        if (demo != null && !demo.isBlank() && !users.containsKey("customer@demo.local")) {
            createUser("customer@demo.local", demo, "customer", "cus_de");
            createUser("restaurant@demo.local", demo, "restaurant", "res_de");
            createUser("rider@demo.local", demo, "rider", "rid_de");
            core.addRestaurant("res_de", 28.6139, 77.2090);
            core.addRider("rid_de", 2);
        }
        Thread.ofPlatform().name("dispatch-worker").daemon().start(() -> {   // wakes at once for a new READY order, else every 300 ms for expiries
            while (true) {
                try { core.wake.poll(300, TimeUnit.MILLISECONDS); core.dispatch(); }
                catch (InterruptedException e) { return; }
                catch (Exception e) { e.printStackTrace(); }
            }
        });
        var server = HttpServer.create(new InetSocketAddress(Integer.parseInt(env("PORT", "8080"))), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", Main::handle);
        server.start();
        System.out.println("Listening on " + server.getAddress().getPort());
    }

    static void handle(HttpExchange x) throws IOException {
        try {
            route(x);
        } catch (ApiException e) {
            error(x, e.status, e.code, e.getMessage());
        } catch (IllegalArgumentException | ClassCastException | NullPointerException | IndexOutOfBoundsException e) {
            error(x, 400, "validation_error", "Invalid request");
        } catch (Exception e) {
            e.printStackTrace();
            error(x, 500, "internal_error", "Something went wrong");
        }
    }

    static void error(HttpExchange x, int status, String code, String message) throws IOException {
        send(x, status, Map.of("error", Map.of("code", code, "message", message)));
    }
    static void send(HttpExchange x, int status, Object body) throws IOException {
        byte[] out = Json.write(body).getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(status, out.length);
        try (var os = x.getResponseBody()) { os.write(out); }
    }

    static String text(Map<?, ?> m, String key) {
        if (m.get(key) instanceof String s && !s.isBlank() && s.length() <= 200) return s;
        throw new ApiException(400, "validation_error", key + " is required");
    }
    static double num(Map<?, ?> m, String key, double min, double max) {
        if (m.get(key) instanceof Number n && n.doubleValue() >= min && n.doubleValue() <= max) return n.doubleValue();
        throw new ApiException(400, "validation_error", key + " must be a number from " + min + " to " + max);
    }
    static Object any(Map<?, ?> m, String... keys) { for (String k : keys) if (m.get(k) != null) return m.get(k); return null; }
    static Map<?, ?> place(Map<?, ?> m, String... keys) {
        for (String k : keys) if (m.get(k) instanceof Map<?, ?> p) return p;
        return null;
    }
    /** lat/lng under any common name. */
    static double lat(Map<?, ?> m) { return num(Map.of("v", Objects.requireNonNull(any(m, "lat", "latitude"))), "v", -90, 90); }
    static double lng(Map<?, ?> m) { return num(Map.of("v", Objects.requireNonNull(any(m, "lng", "lon", "long", "longitude"))), "v", -180, 180); }
    static Map<?, ?> object(String raw) { return (Map<?, ?>) Json.parse(raw.isBlank() ? "{}" : raw); }

    static String[] user(HttpExchange x, String... roles) {
        String h = x.getRequestHeaders().getFirst("Authorization");
        if (h == null || !h.startsWith("Bearer ")) throw new ApiException(401, "unauthorized", "Bearer token required");
        String[] u = auth.verify(h.substring(7));
        if (roles.length > 0 && !u[1].equals("admin") && !Arrays.asList(roles).contains(u[1])) throw Core.forbidden();
        return u;
    }
    static void self(HttpExchange x, String riderId) {
        var u = user(x, "rider");
        if (!u[1].equals("admin") && !u[0].equals(riderId)) throw Core.forbidden();
    }

    static void createUser(String email, String password, String role, String id) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        String[] row = {id, role, Base64.getEncoder().encodeToString(salt), Auth.hashPassword(password, salt)};
        if (users.putIfAbsent(email, row) != null) throw Core.conflict("email_taken", "Email already registered");
        if (core.store != null) core.store.user(email, row);
    }

    static void route(HttpExchange x) throws Exception {
        String method = x.getRequestMethod(), path = x.getRequestURI().getPath();
        String[] p = path.substring(1).split("/");
        byte[] bytes = x.getRequestBody().readNBytes(65_537);
        if (bytes.length > 65_536) throw new ApiException(413, "too_large", "Body too large");
        String raw = new String(bytes, StandardCharsets.UTF_8);
        String r = method + " " + path.replaceAll("/(ord|rid|off)_[0-9a-f]+", "/:id");

        switch (r) {
            case "GET /api/ops/delays" -> { user(x, "admin"); send(x, 200, Map.of("delays", core.delays())); }
            case "GET /demo" -> page(x, Pages.DEMO);
            case "POST /api/eval/pay" -> {   // stands in for the payment provider in the demo page
                if (!EVAL) throw new ApiException(404, "not_found", "No such route");
                String id = text(object(raw), "order_id");
                send(x, 200, core.pay("demo-" + Core.id("evt"), id, core.totalOf(id)));
            }
            case "GET /api/public/map" -> send(x, 200, core.mapData());
            case "GET /api/public/stats" -> send(x, 200, core.stats());
            case "GET /" -> page(x);
            case "GET /health" -> send(x, 200, Map.of("ok", true));
            case "GET /openapi.json" -> docs(x);
            case "GET /docs" -> {
                if (String.valueOf(x.getRequestHeaders().getFirst("Accept")).contains("text/html")) page(x, SWAGGER); else docs(x);
            }
            case "POST /api/auth/register" -> register(x, object(raw));
            case "POST /api/auth/login" -> {
                var b = object(raw);
                core.limit("login:" + text(b, "email"), 10);
                String[] row = users.get(text(b, "email"));
                String password = text(b, "password");
                if (row == null || !MessageDigest.isEqual(row[3].getBytes(),
                        Auth.hashPassword(password, Base64.getDecoder().decode(row[2])).getBytes()))
                    throw new ApiException(401, "unauthorized", "Wrong email or password");
                send(x, 200, Map.of("id", row[0], "token", auth.token(row[0], row[1])));
            }
            case "POST /api/eval/actors" -> actors(x, object(raw));
            case "POST /api/orders" -> createOrder(x, raw);
            case "GET /api/orders/:id" -> {
                var u = user(x);
                send(x, 200, core.get(p[2], u[0], u[1]));
            }
            case "POST /api/orders/:id/status" -> {
                var u = user(x);
                send(x, 200, core.transition(p[2], text(object(raw), "status").toUpperCase(), u[0], u[1]));
            }
            case "GET /api/orders/:id/dispatch" -> {
                var u = user(x, "restaurant");
                send(x, 200, Map.of("events", core.history(p[2], u[0], u[1])));
            }
            case "GET /api/orders/:id/track" -> track(x, p[2]);
            case "POST /api/riders/:id/location" -> {
                self(x, p[2]);
                var b = object(raw);
                core.ping(p[2], lat(b), lng(b));
                send(x, 200, Map.of("ok", true));
            }
            case "GET /api/riders/:id/offers" -> { self(x, p[2]); send(x, 200, Map.of("offers", core.pendingOffers(p[2]))); }
            case "POST /api/riders/:id/offers/:id/accept" -> { self(x, p[2]); send(x, 200, core.accept(p[2], p[4])); }
            case "POST /api/payments/webhook" -> webhook(x, raw);
            case "POST /api/support/ask" -> {
                var u = user(x, "customer");
                core.limit("support:" + u[0], 60);
                send(x, 200, Llm.ask(core, object(raw), u[0], u[1]));
            }
            default -> throw new ApiException(404, "not_found", "No such route");
        }
    }

    static void register(HttpExchange x, Map<?, ?> b) throws IOException {
        String role = text(b, "role"), password = text(b, "password");
        if (!Set.of("customer", "restaurant", "rider").contains(role) || password.length() < 8)
            throw new ApiException(400, "validation_error", "Bad role, or password under 8 characters");
        boolean shop = role.equals("restaurant");
        double lat = shop ? num(b, "lat", -90, 90) : 0, lng = shop ? num(b, "lng", -180, 180) : 0;
        String id = Core.id(role.equals("rider") ? "rid" : shop ? "res" : "cus");
        createUser(text(b, "email"), password, role, id);
        if (role.equals("rider")) core.addRider(id, 2);
        if (shop) core.addRestaurant(id, lat, lng);
        send(x, 201, Map.of("id", id, "token", auth.token(id, role)));
    }

    static void createOrder(HttpExchange x, String raw) throws IOException {
        var u = user(x, "customer");
        String key = x.getRequestHeaders().getFirst("Idempotency-Key");
        if (key == null || key.isBlank()) throw new ApiException(400, "validation_error", "Idempotency-Key header required");
        var b = object(raw);
        String restaurantId = text(Map.of("restaurant_id", String.valueOf(any(b, "restaurant_id", "restaurantId"))), "restaurant_id");
        double total = 0;
        var items = (List<?>) b.get("items");
        boolean priced = items != null && !items.isEmpty() && items.stream().allMatch(i -> any((Map<?, ?>) i, "price", "unit_price", "unitPrice") != null);
        if (!priced) total = num(Map.of("t", Objects.requireNonNull(any(b, "total", "amount"))), "t", 0.01, 1e6);
        else for (Object i : items) {
            var item = (Map<?, ?>) i;
            Object price = any(item, "price", "unit_price", "unitPrice"), qty = any(item, "qty", "quantity");
            total += num(Map.of("p", price), "p", 0, 1e5) * (qty == null ? 1 : num(Map.of("q", qty), "q", 1, 100));
        }
        if (total < 0.01) throw new ApiException(400, "validation_error", "total must be above 0");
        var drop = place(b, "drop", "delivery_location", "dropoff", "delivery", "location", "customer_location", "destination");
        var at = core.restaurants.get(restaurantId);
        double lat = drop != null ? lat(drop) : at == null ? 0 : at.lat;
        double lng = drop != null ? lng(drop) : at == null ? 0 : at.lng;
        send(x, 201, core.create(u[0], key, Base64.getEncoder().encodeToString(Auth.hmac("body", raw)),
                restaurantId, Math.round(total * 100) / 100.0, lat, lng));
    }

    static void actors(HttpExchange x, Map<?, ?> b) throws IOException {
        if (!EVAL) throw new ApiException(404, "not_found", "No such route");
        var near = (Map<?, ?>) b.get("near");
        double lat = num(near, "lat", -90, 90), lng = num(near, "lng", -180, 180);
        int cap = b.containsKey("rider_capacity") ? (int) num(b, "rider_capacity", 1, 10) : 2;
        var out = new LinkedHashMap<String, Object>();
        for (String role : new String[] {"rider", "restaurant", "customer"}) {
            var list = new ArrayList<>();
            for (int i = (int) num(b, role + "s", 0, 1000); i > 0; i--) {
                String id = Core.id(role.equals("rider") ? "rid" : role.equals("restaurant") ? "res" : "cus");
                var m = new LinkedHashMap<String, Object>(Map.of("id", id, "token", auth.token(id, role)));
                if (role.equals("rider")) { core.addRider(id, cap); m.put("capacity", cap); }
                if (role.equals("restaurant")) core.addRestaurant(id, lat, lng);
                list.add(m);
            }
            out.put(role + "s", list);
        }
        send(x, 201, out);
    }

    static void webhook(HttpExchange x, String raw) throws IOException {
        var bad = new ApiException(401, "bad_signature", "Invalid or stale signature");
        var match = java.util.regex.Pattern.compile("t=(\\d{1,12}),v1=([0-9a-f]{64})")
                .matcher(String.valueOf(x.getRequestHeaders().getFirst("X-Signature")));
        if (!match.matches() || Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(match.group(1))) > 300) throw bad;
        byte[] expected = Auth.hmac(WEBHOOK, match.group(1) + "." + raw);
        if (!MessageDigest.isEqual(expected, HexFormat.of().parseHex(match.group(2)))) throw bad;
        var b = object(raw);
        if (!"payment.succeeded".equals(b.get("type"))) throw new ApiException(400, "validation_error", "Unsupported event type");
        var d = (Map<?, ?>) b.get("data");
        send(x, 200, core.pay(text(b, "id"), text(d, "order_id"), num(d, "amount", 0, 1e9)));
    }

    static void track(HttpExchange x, String orderId) throws Exception {
        var u = user(x);
        var queue = core.subscribe(orderId, u[0], u[1]);
        try {
            x.getResponseHeaders().set("Content-Type", "text/event-stream");
            x.getResponseHeaders().set("Cache-Control", "no-cache");
            x.sendResponseHeaders(200, 0);
            var os = x.getResponseBody();
            while (true) {
                String data = queue.poll(15, TimeUnit.SECONDS);
                os.write((data == null ? ": ping\n\n" : "event: update\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } catch (IOException disconnected) {
            x.close();
        } finally {
            core.unsubscribe(orderId, queue);
        }
    }

    static void docs(HttpExchange x) throws IOException {
        var paths = new LinkedHashMap<String, Map<String, Object>>();
        String[][] routes = {   // method, path, body example, needs token
            {"post", "/api/auth/register", "{\"email\":\"a@b.co\",\"password\":\"secret123\",\"role\":\"customer\"}", ""},
            {"post", "/api/auth/login", "{\"email\":\"a@b.co\",\"password\":\"secret123\"}", ""},
            {"post", "/api/orders", "{\"restaurant_id\":\"res_de\",\"items\":[{\"name\":\"dosa\",\"qty\":1,\"price\":90}]}", "y"},
            {"get", "/api/orders/{id}", "", "y"}, {"get", "/api/orders/{id}/track", "", "y"},
            {"post", "/api/orders/{id}/status", "{\"status\":\"ACCEPTED\"}", "y"},
            {"post", "/api/riders/{id}/location", "{\"lat\":28.61,\"lng\":77.2}", "y"},
            {"get", "/api/riders/{id}/offers", "", "y"}, {"post", "/api/riders/{id}/offers/{offerId}/accept", "", "y"},
            {"post", "/api/payments/webhook", "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"ord_x\",\"amount\":90}}", ""},
            {"post", "/api/support/ask", "{\"order_id\":\"ord_x\",\"question\":\"Where is my order?\"}", "y"},
            {"get", "/api/ops/delays", "", "y"}, {"get", "/api/orders/{id}/dispatch", "", "y"},
            {"post", "/api/eval/actors", "{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":28.61,\"lng\":77.2},\"rider_capacity\":2}", ""}};
        for (String[] r : routes) {
            var op = new LinkedHashMap<String, Object>();
            var params = new ArrayList<>();
            for (var m = java.util.regex.Pattern.compile("\\{(\\w+)}").matcher(r[1]); m.find(); )
                params.add(Map.of("name", m.group(1), "in", "path", "required", true, "schema", Map.of("type", "string")));
            if (r[1].equals("/api/orders") || r[1].endsWith("webhook"))
                params.add(Map.of("name", r[1].endsWith("webhook") ? "X-Signature" : "Idempotency-Key", "in", "header", "required", true, "schema", Map.of("type", "string")));
            op.put("parameters", params);
            if (!r[2].isEmpty()) op.put("requestBody", Map.of("content", Map.of("application/json", Map.of("example", Json.parse(r[2])))));
            if (!r[3].isEmpty()) op.put("security", List.of(Map.of("bearer", List.of())));
            op.put("responses", Map.of("2XX", Map.of("description", "Success"), "4XX", Map.of("description", "{error:{code,message}}")));
            paths.computeIfAbsent(r[1], k -> new LinkedHashMap<>()).put(r[0], op);
        }
        send(x, 200, Map.of("openapi", "3.0.3", "info", Map.of("title", "Tomato Live", "version", "0.2"), "paths", paths,
                "components", Map.of("securitySchemes", Map.of("bearer", Map.of("type", "http", "scheme", "bearer")))));
    }

    static void page(HttpExchange x) throws IOException { page(x, PAGE); }
    static void page(HttpExchange x, String html) throws IOException {
        byte[] out = html.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        x.sendResponseHeaders(200, out.length);
        try (var os = x.getResponseBody()) { os.write(out); }
    }

    static final String PAGE = """
<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>Tomato Live</title>
<style>
:root{color-scheme:light dark;--bg:#fff;--fg:#1a1a1a;--card:#f4f4f4;--muted:#666;--red:#d63a2f}
@media(prefers-color-scheme:dark){:root{--bg:#161616;--fg:#eee;--card:#252525;--muted:#aaa}}
body{font:16px system-ui;background:var(--bg);color:var(--fg);max-width:720px;margin:2rem auto;padding:0 1rem}
h1{color:var(--red)} .grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:.75rem}
canvas{width:100%;background:var(--card);border-radius:10px}.card{background:var(--card);border-radius:10px;padding:1rem}.n{font-size:2rem;font-weight:700}.l{color:var(--muted);font-size:.85rem}
a{color:var(--red)}
</style>
<h1>Tomato Live</h1>
<p>Order dispatch and live tracking backend. This page shows live counts only. <a href=/demo>Run the live demo</a> <a href=/docs>API docs</a></p>
<canvas id=m width=680 height=300></canvas><div id=b class=l></div>
<div class=grid id=g></div><h3>Orders by status</h3><div class=grid id=s></div><h3>Delay reasons</h3><div class=grid id=d></div>
<script>
const card=(n,l)=>`<div class=card><div class=n>${n}</div><div class=l>${l}</div></div>`;
async function tick(){try{const r=await (await fetch('/api/public/stats')).json();
g.innerHTML=(r.surge?card('SURGE','more waiting orders than free riders'):'')+card(r.orders,'orders')+card(r.riders_online+' / '+r.riders,'riders online')+card(r.riders_busy,'riders carrying');
s.innerHTML=Object.entries(r.by_status).map(([k,v])=>card(v,k)).join('')||'<span class=l>none yet</span>';
d.innerHTML=Object.entries(r.delay_reasons).map(([k,v])=>card(v,k)).join('')||'<span class=l>no delays</span>';}catch(e){}}
async function draw(){try{const r=await (await fetch('/api/public/map')).json();
const pts=[...r.riders,...r.restaurants,...r.orders];const c=m.getContext('2d');c.clearRect(0,0,m.width,m.height);
if(!pts.length){b.textContent='No riders yet';return}
const la=pts.map(p=>p[0]),lo=pts.map(p=>p[1]),a0=Math.min(...la),a1=Math.max(...la)||a0,o0=Math.min(...lo),o1=Math.max(...lo);
const X=v=>20+(o1==o0?.5:(v-o0)/(o1-o0))*(m.width-40),Y=v=>m.height-20-(a1==a0?.5:(v-a0)/(a1-a0))*(m.height-40);
const dot=(p,col,sz)=>{c.fillStyle=col;c.beginPath();c.arc(X(p[1]),Y(p[0]),sz,0,7);c.fill()};
r.orders.forEach(p=>dot(p,'#e8a100',4));r.restaurants.forEach(p=>dot(p,'#d63a2f',7));r.riders.forEach(p=>dot(p,p[2]?'#2a9d4a':'#4a7fd6',4));
b.textContent='red: restaurants, amber: waiting drops, blue: free riders, green: riders carrying orders';}catch(e){}}
tick();draw();setInterval(tick,2000);setInterval(draw,2000);
</script>
""";

    static final String SWAGGER = """
<!doctype html><meta charset=utf-8><title>Tomato Live API</title>
<link rel=stylesheet href="https://cdn.jsdelivr.net/npm/swagger-ui-dist@5.17.14/swagger-ui.css">
<div id=ui></div>
<script src="https://cdn.jsdelivr.net/npm/swagger-ui-dist@5.17.14/swagger-ui-bundle.js"></script>
<script>SwaggerUIBundle({url:'/openapi.json',dom_id:'#ui'})</script>
""";
}
