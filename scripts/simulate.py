#!/usr/bin/env python3
"""
Tomato Live simulator (G2): N moving riders, M orders spread over a time window, signed payment webhooks,
restaurants marking orders READY, riders accepting/picking up/delivering. At the end it asks the server to check
its own invariants (no double assignment, nobody over capacity) via GET /api/admin/invariants.

Standard library only.

  python3 scripts/simulate.py --base http://localhost:8080 --admin-key <ADMIN_BOOTSTRAP_KEY>
  python3 scripts/simulate.py --base https://your-app --admin-key ... --riders 100 --orders 300 --duration 120
Server needs EVAL_ENABLED=true (actors hook). PAYMENT_WEBHOOK_SECRET defaults to whsec_aiopen_r2_test.
"""
import argparse, hashlib, hmac, json, random, threading, time, urllib.request, urllib.error, uuid

P = argparse.ArgumentParser()
P.add_argument("--base", default="http://localhost:8080")
P.add_argument("--admin-key", default="")
P.add_argument("--riders", type=int, default=100)
P.add_argument("--orders", type=int, default=200)
P.add_argument("--duration", type=int, default=120, help="seconds over which orders are placed")
P.add_argument("--webhook-secret", default="whsec_aiopen_r2_test")
P.add_argument("--lat", type=float, default=12.9716)
P.add_argument("--lng", type=float, default=77.5946)
A = P.parse_args()

lock = threading.Lock()
stats = {"orders_created": 0, "accepted": 0, "accept_conflicts": 0, "delivered": 0, "errors": 0}
order_state = {}  # order_id -> dict(ready_at, assigned_at)
stop = threading.Event()


def http(method, path, body=None, token=None, raw=None, headers=None):
    data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
    req = urllib.request.Request(A.base + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            txt = r.read().decode()
            return r.status, (json.loads(txt) if txt else None)
    except urllib.error.HTTPError as e:
        txt = e.read().decode()
        try:
            return e.code, json.loads(txt)
        except Exception:
            return e.code, txt
    except Exception as e:  # network error
        return 0, str(e)


def webhook(order_id, amount):
    body = json.dumps({"id": "evt_" + uuid.uuid4().hex, "type": "payment.succeeded",
                       "data": {"order_id": order_id, "amount": amount}}).encode()
    t = int(time.time())
    sig = hmac.new(A.webhook_secret.encode(), f"{t}.".encode() + body, hashlib.sha256).hexdigest()
    return http("POST", "/api/payments/webhook", raw=body, headers={"X-Signature": f"t={t},v1={sig}"})


def rider_loop(rider):
    rid, token = rider["id"], rider["token"]
    lat = A.lat + random.uniform(-0.01, 0.01)
    lng = A.lng + random.uniform(-0.01, 0.01)
    carrying = []  # [order_id, pickup_at, deliver_at, picked]
    tick = 0
    while not stop.is_set():
        tick += 1
        lat += random.uniform(-0.0004, 0.0004)
        lng += random.uniform(-0.0004, 0.0004)
        if tick % 5 == 1:
            http("POST", f"/api/riders/{rid}/location", {"lat": lat, "lng": lng}, token)
        s, offers = http("GET", f"/api/riders/{rid}/offers", token=token)
        if s == 200:
            for o in offers["offers"]:
                if random.random() < 0.05:
                    continue  # occasionally ignore an offer so it times out and moves on
                s2, _ = http("POST", f"/api/riders/{rid}/offers/{o['offer_id']}/accept", token=token)
                with lock:
                    if s2 == 200:
                        stats["accepted"] += 1
                        order_state.setdefault(o["order_id"], {})["assigned_at"] = time.time()
                    elif s2 == 409:
                        stats["accept_conflicts"] += 1
                    else:
                        stats["errors"] += 1
                if s2 == 200:
                    now = time.time()
                    carrying.append([o["order_id"], now + random.uniform(2, 5), now + random.uniform(8, 14), False])
        now = time.time()
        for c in list(carrying):
            if not c[3] and now >= c[1]:
                s3, _ = http("POST", f"/api/orders/{c[0]}/status", {"status": "PICKED_UP"}, token)
                c[3] = s3 == 200
            elif c[3] and now >= c[2]:
                s4, _ = http("POST", f"/api/orders/{c[0]}/status", {"status": "DELIVERED"}, token)
                if s4 == 200:
                    carrying.remove(c)
                    with lock:
                        stats["delivered"] += 1
        time.sleep(1)


def place_order(i, customer, restaurants):
    rest = random.choice(restaurants)
    price = random.choice([120, 180, 250, 340])
    body = {"restaurant_id": rest["id"], "items": [{"name": f"item-{i}", "quantity": 1, "price": price}]}
    s, order = http("POST", "/api/orders", body, customer["token"], headers={"Idempotency-Key": f"sim-{uuid.uuid4().hex}"})
    if s not in (200, 201):
        with lock:
            stats["errors"] += 1
        return
    with lock:
        stats["orders_created"] += 1
    ws, _ = webhook(order["id"], order["total"])
    time.sleep(random.uniform(1, 3))  # restaurant prep time
    rs, _ = http("POST", f"/api/orders/{order['id']}/status", {"status": "READY"}, rest["token"])
    with lock:
        order_state.setdefault(order["id"], {})["ready_at"] = time.time()
        if ws != 200 or rs != 200:
            stats["errors"] += 1


def main():
    s, actors = http("POST", "/api/eval/actors", {"riders": A.riders, "restaurants": 10, "customers": 30,
                                                 "near": {"lat": A.lat, "lng": A.lng}, "rider_capacity": 2})
    if s != 200:
        raise SystemExit(f"eval actors failed: {s} {actors} (is EVAL_ENABLED=true?)")
    print(f"created {len(actors['riders'])} riders, {len(actors['restaurants'])} restaurants, {len(actors['customers'])} customers")

    threads = [threading.Thread(target=rider_loop, args=(r,), daemon=True) for r in actors["riders"]]
    for t in threads:
        t.start()

    start = time.time()
    placers = []
    for i in range(A.orders):
        target = start + i * (A.duration / A.orders)
        time.sleep(max(0, target - time.time()))
        t = threading.Thread(target=place_order, args=(i, random.choice(actors["customers"]), actors["restaurants"]), daemon=True)
        t.start()
        placers.append(t)
        if i % 25 == 0:
            with lock:
                print(f"[{int(time.time() - start):>3}s] placed={i + 1} {stats}")
    for t in placers:
        t.join(timeout=30)

    deadline = time.time() + 180
    while time.time() < deadline:
        with lock:
            if stats["delivered"] >= stats["orders_created"]:
                break
        time.sleep(2)
    stop.set()

    print("\nfinal:", stats)
    waits = [v["assigned_at"] - v["ready_at"] for v in order_state.values() if "assigned_at" in v and "ready_at" in v]
    if waits:
        waits.sort()
        print(f"time from READY to rider accepted: median {waits[len(waits) // 2]:.1f}s, p95 {waits[int(len(waits) * 0.95)]:.1f}s, max {waits[-1]:.1f}s")

    if A.admin_key:
        s, admin = http("POST", "/api/auth/register", {"name": "sim-admin", "role": "admin"}, headers={"X-Admin-Key": A.admin_key})
        if s == 201:
            s, inv = http("GET", "/api/admin/invariants", token=admin["token"])
            print("server invariants:", json.dumps(inv))
            ok = inv["double_assigned_orders"] == 0 and inv["over_capacity_riders"] == 0
            print("PASS: zero double assignment, nobody over capacity" if ok else "FAIL: invariant violated")
        else:
            print("could not register admin:", s, admin)
    else:
        print("(pass --admin-key to verify server-side invariants)")


if __name__ == "__main__":
    main()
