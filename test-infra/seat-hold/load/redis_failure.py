#!/usr/bin/env python3
"""Stops Redis while seats are held and booked, and records what is left in Redis and in PostgreSQL.

For every persistence setting and way of stopping, 100 seats are held and 75 of them booked. After Redis is back:
  seats 0-24   another user asks for a seat that is booked in the database
  seats 25-49  the payment of the booking is confirmed
  seats 50-74  the owner asks for the seat again, then the payment is confirmed
  seats 75-99  the owner, who had only held the seat, books it
"""
import argparse
import json
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import subprocess
import time

import stack

NAME = "fairline-seat-load-redis-failure"
PERSISTENCE = {
    "none": ["--save", "", "--appendonly", "no"],
    # The redis image's default save points: snapshots are at least 60 seconds apart.
    "rdb-default": ["--save", "3600 1 300 100 60 10000", "--appendonly", "no"],
    # The setting in the repository's docker-compose.yaml.
    "aof-everysec": ["--save", "3600 1 300 100 60 10000", "--appendonly", "yes", "--appendfsync", "everysec"],
}
# stop: SIGTERM, Redis can save before it exits. kill: SIGKILL. recreate: the container and its anonymous volume
# are deleted, as "docker compose down --volumes" does.
CASES = [("none", "stop"), ("none", "kill"), ("rdb-default", "stop"), ("rdb-default", "kill"),
         ("aof-everysec", "stop"), ("aof-everysec", "kill"), ("aof-everysec", "recreate")]


def owner_of(seat):
    return stack.FIRST_ID + seat


def other_user(seat):
    return stack.FIRST_ID + 1000 + seat


def redis_cli(*args):
    return stack.run(["docker", "exec", NAME, "redis-cli", "--raw", *args]).strip()


def create_redis(persistence):
    subprocess.run(["docker", "rm", "-f", "-v", NAME], capture_output=True)
    stack.run(["docker", "run", "-d", "--name", NAME, "-p", f"127.0.0.1:{stack.REDIS_PORT}:6379",
               "redis:7", "redis-server", *PERSISTENCE[persistence]])
    wait_for_redis()


def wait_for_redis():
    for _ in range(100):
        ping = subprocess.run(["docker", "exec", NAME, "redis-cli", "ping"], text=True, capture_output=True)
        if ping.stdout.strip() == "PONG":
            return
        time.sleep(0.1)
    raise RuntimeError("Redis did not start")


def each(seats, action):
    with ThreadPoolExecutor(8) as pool:
        return list(pool.map(action, seats))


def outcome(result):
    status, body, _ = result
    detail = body.get("outcome") or body.get("action") or body.get("status") if isinstance(body, dict) else ""
    return f"{status} {detail}".strip()


def summary(results):
    return {"responses": dict(Counter(map(outcome, results))),
            "mean_ms": round(sum(r[2] for r in results) / len(results)), "max_ms": round(max(r[2] for r in results))}


def booking_states(first, last):
    rows = stack.psql(f"""SELECT b.status||' (seat '||s.status||')', count(*) FROM ticketing.bookings b
        JOIN ticketing.booking_items bi ON bi.booking_id=b.id JOIN concert.seats s ON s.id=bi.seat_id
        WHERE s.id BETWEEN {stack.FIRST_ID + first} AND {stack.FIRST_ID + last} GROUP BY 1 ORDER BY 1""")
    return dict(line.rsplit("|", 1) for line in rows.splitlines())


def during_outage(bookings):
    """Calls the API while Redis is down."""
    result = {"hold": summary([stack.hold(100 + i, owner_of(100 + i)) for i in range(3)]),
              "confirm": summary([stack.confirm(bookings[25])]),
              "booking": summary([stack.book(75, owner_of(75))])}
    result["booking_status_after_failed_confirm"] = booking_states(25, 25)
    return result


def case(persistence, stop, wait):
    create_redis(persistence)
    stack.seed(2000)
    # The service was connected to the Redis container of the previous case.
    for _ in range(60):
        if stack.request("GET", "/actuator/health/readiness")[0] == 200:
            break
        time.sleep(0.5)
    held = each(range(100), lambda seat: stack.hold(seat, owner_of(seat)))
    booked = each(range(75), lambda seat: stack.book(seat, owner_of(seat)))
    assert all(r[0] == 200 for r in held) and all(r[0] == 201 for r in booked), (summary(held), summary(booked))
    bookings = [r[1]["bookingId"] for r in booked]
    time.sleep(wait)
    ttl_before = int(redis_cli("PTTL", "seat:concert:901:schedule:902:seatId:1000000"))

    stopped = time.monotonic()
    if stop == "stop":
        stack.run(["docker", "stop", NAME])
    else:
        stack.run(["docker", "kill", NAME])
    outage = during_outage(bookings) if (persistence, stop) == ("none", "kill") else None
    if stop == "recreate":
        create_redis(persistence)
    else:
        stack.run(["docker", "start", NAME])
        wait_for_redis()
    down_ms = (time.monotonic() - stopped) * 1000
    for _ in range(60):
        if stack.request("GET", "/actuator/health/readiness")[0] == 200:
            break
        time.sleep(0.1)
    recovered_ms = (time.monotonic() - stopped) * 1000

    survived = len([k for k in redis_cli("KEYS", "seat:concert:901:schedule:902:seatId:*").splitlines() if k])
    ttl_after = int(redis_cli("PTTL", "seat:concert:901:schedule:902:seatId:1000000"))
    active = int(stack.psql("SELECT count(*) FROM ticketing.bookings WHERE status='HOLDING' AND expires_at>now()"))
    result = {"persistence": persistence, "stop": stop, "holds_before": 100, "holds_after": survived,
              "active_bookings_in_database": active, "redis_unavailable_ms": round(down_ms), "service_ready_ms": round(recovered_ms),
              "ttl_ms_before_after": [ttl_before, ttl_after]}
    taken = each(range(25), lambda seat: stack.hold(seat, other_user(seat)))
    result["other_user_holds_booked_seat"] = summary(taken)["responses"]
    result["other_user_then_books"] = summary(each([s for s, r in zip(range(25), taken) if r[0] == 200] or [0],
                                                   lambda seat: stack.book(seat, other_user(seat))))["responses"]
    result["payment_confirmed"] = summary(each(range(25, 50), lambda seat: stack.confirm(bookings[seat])))["responses"]
    result["payment_confirmed_state"] = booking_states(25, 49)
    result["owner_holds_again"] = summary(each(range(50, 75), lambda seat: stack.hold(seat, owner_of(seat))))["responses"]
    result["then_payment_confirmed"] = summary(each(range(50, 75), lambda seat: stack.confirm(bookings[seat])))["responses"]
    result["owner_books_held_seat"] = summary(each(range(75, 100), lambda seat: stack.book(seat, owner_of(seat))))["responses"]
    result["seats_with_two_active_bookings"] = int(stack.psql("""SELECT count(*) FROM (SELECT 1 FROM ticketing.booking_items bi
        JOIN ticketing.bookings b ON b.id=bi.booking_id WHERE b.status='CONFIRMED' OR (b.status='HOLDING' AND b.expires_at>now())
        GROUP BY bi.seat_id HAVING count(*)>1) t"""))
    if outage:
        result["during_outage"] = outage
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--output", type=Path, required=True, help="JSON file to write")
    parser.add_argument("--wait", type=float, default=0, help="Seconds between the last booking and stopping Redis")
    args = parser.parse_args()
    path = stack.classpath()
    stack.start_databases("postgres")
    results = []
    try:
        create_redis("none")
        stack.seed(2000)
        with stack.Server(path):
            for persistence, stop in CASES:
                results.append(case(persistence, stop, args.wait))
                print(json.dumps(results[-1], ensure_ascii=False, indent=2), flush=True)
    finally:
        subprocess.run(["docker", "rm", "-f", "-v", NAME], capture_output=True)
        stack.stop_databases()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(results, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
