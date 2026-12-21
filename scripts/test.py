"""End-to-end test. Run against a fresh server with EVAL_ENABLED=true."""
import json, time, hmac, hashlib, urllib.request, urllib.error
from concurrent.futures import ThreadPoolExecutor
BASE, SECRET = "http://localhost:8080", "whsec_aiopen_r2_test"

def call(method, path, body=None, token=None, headers={}):
    h = dict(headers)
    if token: h["Authorization"] = "Bearer " + token
    data = body if isinstance(body, bytes) else json.dumps(body).encode() if body is not None else None
    try:
        with urllib.request.urlopen(urllib.request.Request(BASE + path, data, h, method=method)) as r:
            return r.status, json.load(r)
    except urllib.error.HTTPError as e:
        return e.code, json.load(e)

def pay(order, eid):
    raw = json.dumps({"id": eid, "type": "payment.succeeded", "data": {"order_id": order["id"], "amount": order["total"]}}).encode()
    t = str(int(time.time()))
    sig = hmac.new(SECRET.encode(), t.encode() + b"." + raw, hashlib.sha256).hexdigest()
    return call("POST", "/api/payments/webhook", raw, headers={"X-Signature": f"t={t},v1={sig}"})

_, a = call("POST", "/api/eval/actors", {"riders": 100, "restaurants": 5, "customers": 20, "near": {"lat": 28.6, "lng": 77.2}, "rider_capacity": 2})
for i, r in enumerate(a["riders"]):
    call("POST", f"/api/riders/{r['id']}/location", {"lat": 28.6 + i * 0.0001, "lng": 77.2}, r["token"])

def make(i):
    c, s = a["customers"][i % 20], a["restaurants"][i % 5]
    body = {"restaurant_id": s["id"], "items": [{"name": "dosa", "qty": 2, "price": 90}], "drop": {"lat": 28.61, "lng": 77.21}}
    st, o = call("POST", "/api/orders", body, c["token"], {"Idempotency-Key": f"k{i}"})
    assert st == 201, o
    assert call("POST", "/api/orders", body, c["token"], {"Idempotency-Key": f"k{i}"})[1]["id"] == o["id"]
    path = f"/api/orders/{o['id']}/status"
    assert call("POST", path, {"status": "ACCEPTED"}, s["token"])[0] == 409   # unpaid
    assert pay(o, f"evt{i}")[0] == 200
    assert pay(o, f"evt{i}")[0] == 409                                         # replay
    for status in ("ACCEPTED", "READY"):
        assert call("POST", path, {"status": status}, s["token"])[0] == 200
    return o["id"]

with ThreadPoolExecutor(20) as pool: ids = list(pool.map(make, range(150)))
time.sleep(1)

accepted = []
for r in a["riders"]:
    found = call("GET", f"/api/riders/{r['id']}/offers", token=r["token"])[1]["offers"]
    assert len(found) <= 2, "capacity exceeded"
    for f in found:
        url = f"/api/riders/{r['id']}/offers/{f['offer_id']}/accept"
        with ThreadPoolExecutor(5) as pool:
            assert all(s == 200 for s, _ in pool.map(lambda _: call("POST", url, token=r["token"]), range(5)))
        accepted.append(f["order_id"])
assert len(accepted) == len(set(accepted)) == 150, len(accepted)
assert call("POST", "/api/payments/webhook", b"{}", headers={"X-Signature": "t=1,v1=" + "0" * 64})[0] == 401
assert call("POST", f"/api/orders/{ids[0]}/status", {"status": "DELIVERED"}, a["restaurants"][0]["token"])[0] == 409
c = a["customers"][0]
assert call("POST", "/api/support/ask", {"order_id": ids[0]}, c["token"])[0] == 200
req = urllib.request.Request(f"{BASE}/api/orders/{ids[0]}/track", headers={"Authorization": "Bearer " + c["token"]})
with urllib.request.urlopen(req, timeout=5) as s:
    assert s.readline() == b"event: update\n"
print("ALL PASSED: 150 orders, no duplicate assignment, capacity respected")
