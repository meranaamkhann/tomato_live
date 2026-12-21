"""End-to-end test against a fresh server with EVAL_ENABLED=true."""
import json, urllib.request
from concurrent.futures import ThreadPoolExecutor
from test_lib import *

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
