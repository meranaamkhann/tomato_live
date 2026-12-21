"""HTTP helpers shared by the test and the simulator."""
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

def actors(riders, restaurants, customers):
    return call("POST", "/api/eval/actors", {"riders": riders, "restaurants": restaurants, "customers": customers,
                "near": {"lat": 28.6, "lng": 77.2}, "rider_capacity": 2})[1]

def ready_order(a, i, key):
    c, s = a["customers"][i % len(a["customers"])], a["restaurants"][i % len(a["restaurants"])]
    body = {"restaurant_id": s["id"], "items": [{"name": "dosa", "qty": 2, "price": 90}], "drop": {"lat": 28.61, "lng": 77.21}}
    o = call("POST", "/api/orders", body, c["token"], {"Idempotency-Key": key})[1]
    assert pay(o, "evt-" + key)[0] == 200
    for status in ("ACCEPTED", "READY"):
        assert call("POST", f"/api/orders/{o['id']}/status", {"status": status}, s["token"])[0] == 200
    return o["id"]
