#!/usr/bin/env python3
"""Run the local sandbox walkthrough or a bounded synthetic load profile."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
import json
import math
import platform
import secrets
import statistics
import subprocess
import sys
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[1]
ENV = ROOT / ".env"
SECRETS = (
    "PAYROUTE_DB_PASSWORD", "PAYROUTE_DEMO_KEY", "PAYROUTE_SECOND_KEY", "PAYROUTE_ADMIN_KEY",
    "PAYROUTE_NORTH_SECRET", "PAYROUTE_RIVER_SECRET", "PAYROUTE_SIM_CONTROL_KEY",
)


def initialize():
    defaults = (ROOT / ".env.example").read_text(encoding="utf-8").splitlines()
    try:
        with ENV.open("x", encoding="utf-8") as output:
            for line in defaults:
                key = line.partition("=")[0]
                output.write(f"{key}={secrets.token_hex(24)}\n" if key in SECRETS else line + "\n")
    except FileExistsError:
        print("Using existing .env")
    else:
        print("Generated sandbox credentials in .env")


def request(url, path, method="GET", body=None, headers=None, expected=200):
    headers = dict(headers or {})
    if body is not None:
        headers["Content-Type"] = "application/json"
        body = (body if isinstance(body, str) else json.dumps(body, separators=(",", ":"))).encode("utf-8")
    try:
        with urlopen(Request(url + path, data=body, headers=headers, method=method), timeout=8) as response:
            status, payload = response.status, response.read()
    except HTTPError as error:
        status, payload = error.code, error.read()
    if status != expected:
        raise AssertionError(f"{method} {path} returned {status}, expected {expected}: {payload[:300]!r}")
    return json.loads(payload) if payload else None


def await_value(action, condition, timeout=24):
    stop = time.monotonic() + timeout
    while True:
        value = action()
        if condition(value):
            return value
        if time.monotonic() >= stop:
            raise AssertionError(f"Timed out while waiting for condition: {value!r}")
        time.sleep(.10)


def compose(*args, capture=False):
    return subprocess.run(["docker", "compose", *args], cwd=ROOT, check=True, text=True,
                          capture_output=capture).stdout


def require(condition, message):
    if not condition:
        raise AssertionError(message)


class Sandbox:
    def __init__(self):
        values = dict(line.split("=", 1) for line in ENV.read_text(encoding="utf-8").splitlines()
                      if line and not line.startswith("#"))
        self.gateway = f"http://127.0.0.1:{values['PAYROUTE_GATEWAY_PORT']}"
        self.north = f"http://127.0.0.1:{values['PAYROUTE_NORTH_PORT']}"
        self.river = f"http://127.0.0.1:{values['PAYROUTE_RIVER_PORT']}"
        self.merchant = {"Authorization": f"Bearer {values['PAYROUTE_DEMO_KEY']}"}
        self.second = {"Authorization": f"Bearer {values['PAYROUTE_SECOND_KEY']}"}
        self.admin = {"Authorization": f"Bearer {values['PAYROUTE_ADMIN_KEY']}"}
        self.control = {"X-Control-Key": values["PAYROUTE_SIM_CONTROL_KEY"]}

    def api(self, path, method="GET", body=None, headers=None, expected=200):
        return request(self.gateway, "/api/v1" + path, method, body,
                       self.merchant if headers is None else headers, expected)

    def control_call(self, host, path, method="GET"):
        return request(host, "/__control" + path, method, headers=self.control)

    def mode(self, host, mode):
        return self.control_call(host, "/mode/" + mode, "PUT")

    def ledger(self, host):
        return self.control_call(host, "/ledger")

    def create(self, key, amount=10000, expected=202):
        return self.api("/payments", "POST", {
            "amountMinor": amount, "currency": "USD", "paymentMethodToken": "tok_card_demo",
            "merchantReference": key,
        }, self.merchant | {"Idempotency-Key": key}, expected)

    def payment(self, payment_id, status):
        return await_value(lambda: self.api(f"/payments/{payment_id}"), lambda row: row["status"] == status)

    def webhook(self, event, signature=None, expected=200):
        return self.api("/webhooks/northpay", "POST", event["body"], {
            "X-PayRoute-Timestamp": event["timestamp"],
            "X-PayRoute-Signature": signature or event["signature"],
        }, expected)

    def db(self, sql):
        return compose("exec", "-T", "postgres", "psql", "-XAt", "-U", "payroute", "-d", "payroute",
                       "-c", sql, capture=True).strip().splitlines()[-1]


def smoke(box, recovery):
    run = "smoke-" + uuid4().hex
    report = {}
    for host in (box.gateway, box.north, box.river):
        require(request(host, "/actuator/health/readiness")["status"] == "UP", "Service not ready")
    box.mode(box.north, "HEALTHY")
    box.mode(box.river, "HEALTHY")
    north_before = box.ledger(box.north)["chargeEffects"]
    river_before = box.ledger(box.river)["chargeEffects"]
    try:
        first = box.create(run + "-normal")
        first_id = first["id"]
        normal = box.payment(first_id, "SUCCEEDED")
        require(normal["provider"] == "northpay" and normal["capturedMinor"] == 10000, "Normal capture")
        require(box.create(run + "-normal")["id"] == first_id, "Payment replay must return the original ID")
        conflict = box.create(run + "-normal", 10001, 409)
        box.api(f"/payments/{first_id}", headers=box.second, expected=404)
        attempt = box.api(f"/payments/{first_id}/attempts")[0]
        require(attempt["routing"]["chosenProvider"] == "northpay", "Routing audit has the chosen provider")
        report["normal"] = normal
        report["routing"] = attempt["routing"]
        report["paymentConflict"] = conflict["status"]

        def refund(amount, suffix="refund", expected=202):
            return box.api(f"/payments/{first_id}/refunds", "POST", {"amountMinor": amount},
                           box.merchant | {"Idempotency-Key": run + "-" + suffix}, expected)

        accepted = refund(3000)
        refund_id = accepted["id"]
        settled = await_value(lambda: box.api(f"/refunds/{refund_id}"), lambda row: row["status"] == "SUCCEEDED")
        require(refund(3000)["id"] == refund_id, "Refund replay must return the original ID")
        refund(7001, "excess", 409)
        balance = box.api(f"/payments/{first_id}")
        require(balance["refundedMinor"] == 3000 and balance["reservedMinor"] == 0, "Refunded balance")
        report["refund"] = settled
        report["refundedMinor"] = balance["refundedMinor"]

        box.mode(box.north, "AFTER_TIMEOUT")
        second = box.create(run + "-ambiguous")
        disputed = box.payment(second["id"], "UNKNOWN")
        attempt_id = box.api(f"/payments/{second['id']}/attempts")[0]["attempt"]["id"]
        remote = [row for row in box.ledger(box.north)["entries"] if row["requestId"] == attempt_id]
        require(len(remote) == 1 and remote[0]["outcome"] == "SUCCESS", "North recorded one charge")
        require(box.ledger(box.river)["chargeEffects"] == river_before, "River must not charge after ambiguity")
        report["ambiguous"] = disputed
        report["ambiguousRemote"] = remote[0]
        report["riverDuringAmbiguityDelta"] = 0
        if recovery:
            compose("restart", "gateway")
            await_value(lambda: safe_health(box.gateway), lambda ready: ready, timeout=90)
            require(box.api(f"/payments/{second['id']}")["status"] == "UNKNOWN", "Unknown persisted across restart")
            report["gatewayRestartStatus"] = "UNKNOWN"
        box.mode(box.north, "HEALTHY")
        report["lookupRecovery"] = box.payment(second["id"], "SUCCEEDED")
        require(box.ledger(box.north)["chargeEffects"] == north_before + 2, "North charge effects after lookup")
        require(box.ledger(box.river)["chargeEffects"] == river_before, "River remains unused")

        box.mode(box.north, "SAFE_UNAVAILABLE")
        third = box.create(run + "-fallback")
        fallback = box.payment(third["id"], "SUCCEEDED")
        attempts = box.api(f"/payments/{third['id']}/attempts")
        require(fallback["provider"] == "riverpay" and len(attempts) == 2
                and attempts[0]["attempt"]["state"] == "NOT_PROCESSED", "Fallback requires a sealed key")
        require(box.ledger(box.north)["chargeEffects"] == north_before + 2
                and box.ledger(box.river)["chargeEffects"] == river_before + 1, "Exactly one safe fallback effect")
        report["fallback"] = {"status": fallback["status"], "attemptStates": [a["attempt"]["state"] for a in attempts]}
        box.mode(box.north, "HEALTHY")

        event = box.control_call(box.north, f"/webhook/{attempt_id}/{run}-webhook?outcome=DECLINED")
        report["lateWebhook"] = box.webhook(event)["disposition"]
        report["duplicateWebhook"] = box.webhook(event)["disposition"]
        report["invalidSignature"] = box.webhook(event, "0" * 64, 401)["status"]
        require(report["lateWebhook"] == "STALE" and report["duplicateWebhook"] == "DUPLICATE", "Webhook dispositions")
        require(box.api(f"/payments/{second['id']}")["status"] == "SUCCEEDED", "Late webhook changed terminal state")
        box.control_call(box.north, "/statement/DUPLICATE", "PUT")
        statement = box.api("/admin/reconciliation/statement/northpay", headers=box.admin)
        report["statementFindings"] = sorted({entry["finding"] for entry in statement["entries"]})
        require("DUPLICATE" in report["statementFindings"], "Reconciliation must identify duplicate statement entries")
        box.control_call(box.north, "/statement/NONE", "PUT")

        if recovery:
            compose("stop", "kafka")
            try:
                outage = box.create(run + "-broker")
                require(box.payment(outage["id"], "SUCCEEDED")["capturedMinor"] == 10000, "Broker outage blocked payment")
                count_query = ("SELECT count(*) FROM outbox_events WHERE aggregate_id='"
                               + outage["id"] + "' AND published_at IS NULL")
                count = int(box.db(count_query))
                require(count > 0, "Expected durable unpublished events during outage")
                report["kafkaPendingDuringOutage"] = count
            finally:
                compose("up", "-d", "--wait", "kafka")
            await_value(lambda: int(box.db(count_query)), lambda value: value == 0, timeout=90)
            receipt_query = ("SELECT count(*) FROM consumed_events WHERE payload->>'aggregateId'='" + outage["id"] + "'")
            report["kafkaReceiptsAfterRecovery"] = await_value(
                lambda: int(box.db(receipt_query)), lambda value: value >= count, timeout=50)
        return report
    finally:
        box.mode(box.north, "HEALTHY")
        box.mode(box.river, "HEALTHY")
        box.control_call(box.north, "/statement/NONE", "PUT")


def safe_health(url):
    try:
        return request(url, "/actuator/health/readiness")["status"] == "UP"
    except (AssertionError, OSError):
        return False


def performance(box, count, concurrency, warmup):
    box.mode(box.north, "HEALTHY")
    box.mode(box.river, "HEALTHY")
    prefix = "load-" + uuid4().hex
    terminal = {"SUCCEEDED", "UNKNOWN", "FAILED", "DECLINED"}

    def operation(index):
        start = time.perf_counter()
        payment = box.create(f"{prefix}-{index}", 100 + abs(index))
        completed = await_value(lambda: box.api(f"/payments/{payment['id']}"),
                                lambda row: row["status"] in terminal)
        return completed["status"], 1000 * (time.perf_counter() - start)

    def routing_metric(name):
        record = request(box.gateway, "/actuator/metrics/payroute.routing.duration")
        return next(item["value"] for item in record["measurements"] if item["statistic"] == name)

    with ThreadPoolExecutor(max_workers=concurrency) as pool:
        list(pool.map(operation, range(-warmup, 0)))
        old_total, old_count = routing_metric("TOTAL_TIME"), routing_metric("COUNT")
        start = time.perf_counter()
        samples = list(pool.map(operation, range(count)))
        seconds = time.perf_counter() - start
    times = sorted(elapsed for _, elapsed in samples)
    return {
        "timestampUtc": datetime.now(timezone.utc).isoformat(),
        "host": platform.system() + " " + platform.release(),
        "profile": "synthetic, fixed simulator delay from Compose",
        "concurrency": concurrency, "warmup": warmup, "sampleCount": count,
        "paymentsPerSecond": round(count / seconds, 2),
        "paymentMedianMs": round(statistics.median(times), 2),
        "paymentP95Ms": round(times[math.ceil(.95 * count) - 1], 2),
        "paymentP99Ms": round(times[math.ceil(.99 * count) - 1], 2),
        "routingMeanMs": round(1000 * (routing_metric("TOTAL_TIME") - old_total)
                               / (routing_metric("COUNT") - old_count), 3),
        "statuses": {state: sum(actual == state for actual, _ in samples) for state in sorted(terminal)},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("init")
    smoke_parser = sub.add_parser("smoke")
    smoke_parser.add_argument("--recovery", action="store_true")
    load_parser = sub.add_parser("load")
    load_parser.add_argument("--count", type=int, default=100)
    load_parser.add_argument("--concurrency", type=int, default=4)
    load_parser.add_argument("--warmup", type=int, default=12)
    args = parser.parse_args()
    if args.command == "init":
        initialize()
        return
    box = Sandbox()
    if args.command == "load" and not (1 <= args.concurrency <= 8 and 1 <= args.count <= 500 and 1 <= args.warmup <= 100):
        parser.error("Load requires 1–8 concurrent clients, 1–500 samples and 1–100 warmup requests")
    result = (smoke(box, args.recovery) if args.command == "smoke"
              else performance(box, args.count, args.concurrency, args.warmup))
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    main()
