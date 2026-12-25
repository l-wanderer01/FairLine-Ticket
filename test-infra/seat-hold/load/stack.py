"""Shared helpers: the seat-test PostgreSQL and Redis containers and a locally started ticketing service."""
import base64
import hashlib
import hmac
import json
import os
from pathlib import Path
import subprocess
import time
import urllib.error
import urllib.request

HERE = Path(__file__).resolve().parent
SEAT_HOLD = HERE.parent
REPO = SEAT_HOLD.parents[1]
COMPOSE = ["docker", "compose", "--project-name", "fairline-seat-load",
           "--file", str(SEAT_HOLD / "compose.yaml"), "--env-file", str(SEAT_HOLD / ".env.example")]
ENV = dict(line.split("=", 1) for line in (SEAT_HOLD / ".env.example").read_text().splitlines()
           if line and not line.startswith("#"))
PORT = 28090
BASE = f"http://127.0.0.1:{PORT}"
JWT_SECRET = ENV["SEAT_TEST_JWT_SECRET"]
INTERNAL_TOKEN = ENV["SEAT_TEST_INTERNAL_API_TOKEN"]
REDIS_PORT = ENV["SEAT_TEST_REDIS_PORT"]
CONCERT, SCHEDULE, FIRST_ID = 901, 902, 1_000_000


def run(args, **kwargs):
    return subprocess.run(args, text=True, check=True, stdout=subprocess.PIPE, **kwargs).stdout


def psql(sql, **variables):
    args = COMPOSE + ["exec", "-T", "postgres", "psql", "-U", ENV["SEAT_TEST_DB_USER"], "-d", "seat_test",
                      "-v", "ON_ERROR_STOP=1", "-q", "-A", "-t"]
    for name, value in variables.items():
        args += ["-v", f"{name}={value}"]
    return run(args, input=sql).strip()


def start_databases(*services):
    # postgres:17 runs 01-schema.sql only when its volume is new, so always start from empty volumes.
    # This compose project name is used by the load test alone.
    run(COMPOSE + ["down", "--volumes"], stderr=subprocess.DEVNULL)
    run(COMPOSE + ["up", "-d", "--wait", *services], stderr=subprocess.DEVNULL)
    psql((REPO / "storage-comparison/src/main/resources/schema.sql").read_text())


def stop_databases():
    run(COMPOSE + ["down", "--volumes"], stderr=subprocess.DEVNULL)


def seed(seats):
    psql((HERE / "seed.sql").read_text(), seats=seats)


def classpath():
    return run(["bash", "gradlew", "-q", ":ticketing-service:seatLoadClasspath"], cwd=REPO).strip().splitlines()[-1]


class Server:
    """The ticketing service with the seat-test profile, stopped when the block ends."""

    def __init__(self, path, store="redis", log="/tmp/seat-load-server.log"):
        self.command = ["java", "-Xms1g", "-Xmx1g", "-cp", path,
                        "com.example.SKALA_Mini_Project_1.seatload.SeatLoadServer",
                        "--spring.profiles.active=seat-test", f"--seat.hold.store={store}"]
        self.log = log

    def __enter__(self):
        env = dict(os.environ, SERVER_PORT=str(PORT), REDIS_HOST="127.0.0.1", REDIS_PORT=REDIS_PORT,
                   DB_URL=f"jdbc:postgresql://127.0.0.1:{ENV['SEAT_TEST_POSTGRES_PORT']}/seat_test"
                          "?currentSchema=ticketing,concert,queue,auth,public",
                   DB_USER=ENV["SEAT_TEST_DB_USER"], DB_PASSWORD=ENV["SEAT_TEST_DB_PASSWORD"],
                   JWT_SECRET=JWT_SECRET, TICKETING_INTERNAL_API_TOKEN=INTERNAL_TOKEN)
        self.output = open(self.log, "w")
        self.process = subprocess.Popen(self.command, env=env, stdout=self.output, stderr=subprocess.STDOUT)
        try:
            for _ in range(120):
                if self.process.poll() is not None:
                    raise RuntimeError(f"The service stopped during startup, see {self.log}")
                if request("GET", "/actuator/health/readiness")[0] == 200:
                    return self
                time.sleep(1)
            raise RuntimeError(f"The service did not become ready, see {self.log}")
        except BaseException:
            self.__exit__()
            raise

    def __exit__(self, *_):
        self.process.terminate()
        self.process.wait(30)
        self.output.close()


def token(user):
    def encode(value):
        return base64.urlsafe_b64encode(value).rstrip(b"=")
    now = int(time.time())
    payload = encode(b'{"alg":"HS256","typ":"JWT"}') + b"." + encode(json.dumps(
        {"sub": str(user), "email": f"load-{user}@seat-test.invalid", "iat": now, "exp": now + 7200}).encode())
    return (payload + b"." + encode(hmac.new(JWT_SECRET.encode(), payload, hashlib.sha256).digest())).decode()


def request(method, path, body=None, user=None, internal=False, timeout=30):
    """Returns (HTTP status, decoded body, milliseconds). Status 0 means no response."""
    headers = {"Content-Type": "application/json"}
    if user is not None:
        headers["Authorization"] = "Bearer " + token(user)
    if internal:
        headers["X-Internal-Api-Key"] = INTERNAL_TOKEN
    call = urllib.request.Request(BASE + path, method=method, headers=headers,
                                  data=None if body is None else json.dumps(body).encode())
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    began = time.monotonic()
    try:
        with opener.open(call, timeout=timeout) as response:
            status, raw = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, raw = error.code, error.read()
    except OSError:
        status, raw = 0, b""
    elapsed = (time.monotonic() - began) * 1000
    try:
        return status, json.loads(raw), elapsed
    except ValueError:
        return status, raw.decode(errors="replace"), elapsed


def hold(seat, user):
    return request("POST", "/api/seats/hold", {"scheduleId": SCHEDULE, "section": "L",
                                               "rowNumber": seat // 1000, "seatNumber": seat % 1000}, user=user)


def book(seat, user):
    return request("POST", "/api/bookings", {"concertId": CONCERT, "seatIds": [FIRST_ID + seat]}, user=user)


def confirm(booking):
    return request("POST", "/internal/finalizations/confirm",
                   {"bookingId": booking, "pgOrderId": "load", "pgPaymentKey": "load", "amount": 10000}, internal=True)
