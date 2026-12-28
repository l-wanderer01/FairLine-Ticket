#!/usr/bin/env python3
"""Fixed-arrival-rate HTTP load on the ticketing service, followed by a consistency check of every phase.

steps:     raises the rate step by step to find where a store stops keeping up
sustained: keeps one rate for a longer time, several times
"""
import argparse
import csv
import json
import os
from pathlib import Path
import subprocess
import threading
import time

import stack

# Decided before the first run. A phase is stable only if all of them hold.
MAX_ERROR_RATE = 0.001
MAX_UNSENT_RATE = 0.001
MAX_P95_MS = 500
WARMUP_RATE, WARMUP_SECONDS = 300, 40
K6_IMAGE = "grafana/k6:2.4.0"
COLUMNS = ["phase", "store", "mode", "run", "target_rate", "seconds", "scheduled", "unsent", "completed", "completed_per_second",
           "success", "success_per_second", "rejected", "errors", "timeouts", "error_rate", "mean_ms", "p50_ms", "p95_ms", "p99_ms",
           "max_ms", "success_mean_ms", "success_p95_ms", "flows", "flow_mean_ms", "flow_p95_ms",
           "cpu_total_pct", "cpu_service_cores", "cpu_postgres_cores", "cpu_redis_cores", "cpu_k6_cores",
           "stored_holds", "duplicate_seats", "users_over_limit", "confirmed_bookings", "reserved_seats", "status_mismatches",
           "consistent", "stable"]


def cpu_ticks():
    fields = [int(x) for x in Path("/proc/stat").read_text().splitlines()[0].split()[1:9]]
    return sum(fields) - fields[3] - fields[4], sum(fields)


def process_seconds(pid):
    fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
    return (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")


def container_cores(samples, stop):
    while not stop.is_set():
        out = stack.run(["docker", "stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}}"])
        for line in out.splitlines():
            name, percent = line.split()
            for key in ("postgres", "redis", "k6"):
                if key in name and "seat-load" in name:
                    samples.setdefault(key, []).append(float(percent.rstrip("%")) / 100)
        stop.wait(3)


def k6(mode, rate, seconds, offset, hot_seats):
    env = {"BASE": stack.BASE, "MODE": mode, "RATE": rate, "DURATION": f"{seconds}s", "OFFSET": offset,
           "HOT_SEATS": hot_seats, "JWT_SECRET": stack.JWT_SECRET, "INTERNAL_TOKEN": stack.INTERNAL_TOKEN}
    args = ["docker", "run", "--rm", "-i", "--network", "host", "--name", "seat-load-k6"]
    for name, value in env.items():
        args += ["-e", f"{name}={value}"]
    script = (stack.HERE / "load.js").read_text()
    result = subprocess.run(args + [K6_IMAGE, "run", "--quiet", "--no-usage-report", "-"], input=script, text=True, capture_output=True)
    if result.returncode:
        raise RuntimeError(result.stderr[-2000:])
    return json.loads(result.stdout[result.stdout.index("{"):])


def redis_holds():
    """Owners of the seats held in Redis, keyed by seat."""
    script = ("local c='0'; local r={}; repeat local s=redis.call('SCAN',c,'MATCH','seat:concert:901:schedule:902:seatId:*','COUNT',5000); "
              "c=s[1]; for _,k in ipairs(s[2]) do r[#r+1]=k; r[#r+1]=redis.call('GET',k) end until c=='0'; return r")
    lines = stack.run(stack.COMPOSE + ["exec", "-T", "redis", "redis-cli", "--raw", "EVAL", script, "0"]).split()
    return dict(zip(lines[::2], lines[1::2]))


def consistency(store, mode, success):
    if store == "redis":
        owners = redis_holds()
        held = {}
        for hold in owners.values():
            owner = hold.split(":")[0]  # the value is userId:holdToken
            held[owner] = held.get(owner, 0) + 1
        stored, over_limit = len(owners), sum(n > 4 for n in held.values())
    else:
        stored = int(stack.psql("SELECT count(*) FROM comparison_hold WHERE concert_id=901"))
        over_limit = int(stack.psql("SELECT count(*) FROM (SELECT 1 FROM comparison_hold WHERE concert_id=901 GROUP BY user_id HAVING count(*)>4) t"))
    duplicates = int(stack.psql("""SELECT count(*) FROM (SELECT 1 FROM ticketing.booking_items bi JOIN ticketing.bookings b ON b.id=bi.booking_id
        WHERE b.status='CONFIRMED' OR (b.status='HOLDING' AND b.expires_at>now()) GROUP BY bi.seat_id HAVING count(*)>1) t"""))
    confirmed = int(stack.psql("SELECT count(*) FROM ticketing.bookings WHERE status='CONFIRMED'"))
    reserved = int(stack.psql("SELECT count(*) FROM concert.seats WHERE status='RESERVED'"))
    mismatches = int(stack.psql("""SELECT count(*) FROM ticketing.bookings b JOIN ticketing.booking_items bi ON bi.booking_id=b.id
        JOIN concert.seats s ON s.id=bi.seat_id WHERE (b.status='CONFIRMED') <> (s.status='RESERVED')"""))
    outbox = int(stack.psql("SELECT count(*) FROM ticketing.ticketing_outbox WHERE event_type='booking.confirmed'"))
    ok = duplicates == over_limit == mismatches == 0 and confirmed == reserved == outbox
    # A confirmation releases the hold, so stored holds equal successful holds only without the flow.
    ok = ok and (stored == 0 if mode == "flow" else stored == success)
    return stored, duplicates, over_limit, confirmed, reserved, mismatches, ok


def phase(server, name, store, mode, run_number, rate, seconds, seats):
    needed = rate * seconds * 11 // 10
    if mode != "hot" and needed > seats:
        raise ValueError(f"{rate}/s for {seconds}s needs {needed} seats, seeded {seats}")
    stack.psql((stack.HERE / "background.sql").read_text())
    stack.run(stack.COMPOSE + ["exec", "-T", "redis", "redis-cli", "FLUSHALL"])
    samples, stop = {}, threading.Event()
    sampler = threading.Thread(target=container_cores, args=(samples, stop))
    busy, total = cpu_ticks()
    service, began = process_seconds(server.process.pid), time.monotonic()
    sampler.start()
    try:
        metrics = k6(mode, rate, seconds, 0, 1000)
    finally:
        elapsed = time.monotonic() - began
        busy_after, total_after = cpu_ticks()
        service = process_seconds(server.process.pid) - service
        stop.set()
        sampler.join()

    def count(metric):
        return int(metrics.get(metric, {}).get("values", {}).get("count", 0))

    def value(metric, stat):
        return round(metrics.get(metric, {}).get("values", {}).get(stat, 0), 3)

    def cores(key):
        return round(sum(samples.get(key, [0])) / len(samples.get(key, [0])), 2)

    requests = 3 if mode == "flow" else 1
    scheduled, unsent = rate * seconds, count("dropped_iterations")
    success, rejected, errors = count("result_success"), count("result_rejected"), count("result_error")
    completed = success + rejected + errors
    stored, duplicates, over_limit, confirmed, reserved, mismatches, consistent = consistency(store, mode, success)
    error_rate = errors / max(completed, 1)
    p95 = value("all_ms", "p(95)")
    row = dict(zip(COLUMNS, [
        name, store, mode, run_number, rate, seconds, scheduled, unsent, completed, round(completed / seconds, 1),
        success, round(success / seconds, 1), rejected, errors, count("result_timeout"), round(error_rate, 5),
        value("all_ms", "avg"), value("all_ms", "med"), p95, value("all_ms", "p(99)"), value("all_ms", "max"),
        value("success_ms", "avg"), value("success_ms", "p(95)"), count("flow_ms"), value("flow_ms", "avg"), value("flow_ms", "p(95)"),
        round(100 * (busy_after - busy) / (total_after - total), 1), round(service / elapsed, 2),
        cores("postgres"), cores("redis"), cores("k6"),
        stored, duplicates, over_limit, confirmed, reserved, mismatches, consistent,
        consistent and error_rate < MAX_ERROR_RATE and unsent / scheduled < MAX_UNSENT_RATE and p95 < MAX_P95_MS]))
    print(json.dumps({k: row[k] for k in ("phase", "store", "mode", "run", "target_rate", "unsent", "completed_per_second", "success", "rejected",
                                          "errors", "mean_ms", "p95_ms", "cpu_total_pct", "cpu_service_cores", "consistent", "stable")}), flush=True)
    return row


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("phase", choices=["steps", "sustained"])
    parser.add_argument("--stores", nargs="+", default=["redis", "pg-user-lock", "pg-schedule-lock"])
    parser.add_argument("--mode", choices=["independent", "hot", "flow"], default="independent")
    parser.add_argument("--rates", nargs="+", type=int, required=True)
    parser.add_argument("--seconds", type=int, default=20)
    parser.add_argument("--repeats", type=int, default=1)
    parser.add_argument("--output", type=Path, required=True, help="CSV file to append to")
    args = parser.parse_args()
    if args.mode == "flow" and args.stores != ["redis"]:
        parser.error("Bookings and confirmations read holds from Redis, so --mode flow needs --stores redis")
    seats = max([WARMUP_RATE * WARMUP_SECONDS] + [rate * args.seconds for rate in args.rates]) * 12 // 10
    path = stack.classpath()
    stack.start_databases("postgres", "redis")
    try:
        stack.seed(seats)
        for run_number in range(1, args.repeats + 1):
            for store in args.stores if run_number % 2 else args.stores[::-1]:
                with stack.Server(path, store) as server:
                    phase(server, "warmup", store, args.mode, run_number, WARMUP_RATE, WARMUP_SECONDS, seats)
                    for rate in args.rates:
                        row = phase(server, args.phase, store, args.mode, run_number, rate, args.seconds, seats)
                        new = not args.output.exists()
                        args.output.parent.mkdir(parents=True, exist_ok=True)
                        with args.output.open("a", newline="") as file:
                            writer = csv.DictWriter(file, COLUMNS)
                            if new:
                                writer.writeheader()
                            writer.writerow(row)
    finally:
        stack.stop_databases()


if __name__ == "__main__":
    main()
