// Fixed arrival rate over HTTP. MODE:
//   independent  every request holds a seat nobody else asks for; a user holds four seats
//   hot          every request comes from a new user and picks one of HOT_SEATS seats at random
//   flow         one iteration is hold, booking and internal confirmation of one seat
import http from 'k6/http';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const BASE = __ENV.BASE;
const MODE = __ENV.MODE;
const OFFSET = Number(__ENV.OFFSET || 0);
const HOT_SEATS = Number(__ENV.HOT_SEATS || 1000);
const TIMEOUT = '10s';

export const options = {
  discardResponseBodies: MODE !== 'flow',
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max', 'count'],
  scenarios: {
    load: {
      executor: 'constant-arrival-rate',
      rate: Number(__ENV.RATE),
      timeUnit: '1s',
      duration: __ENV.DURATION,
      preAllocatedVUs: 400,
      maxVUs: 400,
      gracefulStop: '15s',
    },
  },
};

const held = new Counter('result_success');
const rejected = new Counter('result_rejected');
const failed = new Counter('result_error');
const timedOut = new Counter('result_timeout');
const all = new Trend('all_ms', true);
const successMs = new Trend('success_ms', true);
const rejectedMs = new Trend('rejected_ms', true);
const flowMs = new Trend('flow_ms', true);

const header = encoding.b64encode(JSON.stringify({ alg: 'HS256', typ: 'JWT' }), 'rawurl');
const issuedAt = Math.floor(Date.now() / 1000);

function headers(user) {
  const body = encoding.b64encode(JSON.stringify({
    sub: String(user), email: `load-${user}@seat-test.invalid`, iat: issuedAt, exp: issuedAt + 7200,
  }), 'rawurl');
  const signature = crypto.hmac('sha256', __ENV.JWT_SECRET, `${header}.${body}`, 'base64rawurl');
  return { 'Content-Type': 'application/json', Authorization: `Bearer ${header}.${body}.${signature}` };
}

function record(response) {
  all.add(response.timings.duration);
  if (response.status === 200 || response.status === 201) {
    held.add(1);
    successMs.add(response.timings.duration);
    return true;
  }
  if (response.status === 409 || response.status === 400) {
    rejected.add(1);
    rejectedMs.add(response.timings.duration);
    return false;
  }
  failed.add(1);
  if (response.error_code === 1050) timedOut.add(1);
  return false;
}

function post(path, body, requestHeaders) {
  return http.post(`${BASE}${path}`, JSON.stringify(body), { headers: requestHeaders, timeout: TIMEOUT });
}

function hold(seat, requestHeaders) {
  return record(post('/api/seats/hold', {
    scheduleId: 902, section: 'L', rowNumber: Math.floor(seat / 1000), seatNumber: seat % 1000,
  }, requestHeaders));
}

export default function () {
  const i = OFFSET + exec.scenario.iterationInTest;
  if (MODE === 'independent') {
    hold(i, headers(1000000 + Math.floor(i / 4)));
    return;
  }
  const auth = headers(1000000 + i);
  if (MODE === 'hot') {
    hold(OFFSET + Math.floor(Math.random() * HOT_SEATS), auth);
    return;
  }
  const started = Date.now();
  if (!hold(i, auth)) return;
  const booking = post('/api/bookings', { concertId: 901, seatIds: [1000000 + i] }, auth);
  if (!record(booking)) return;
  const confirmation = post('/internal/finalizations/confirm', {
    bookingId: booking.json('bookingId'), pgOrderId: `load-${i}`, pgPaymentKey: `load-${i}`, amount: 10000,
  }, { 'Content-Type': 'application/json', 'X-Internal-Api-Key': __ENV.INTERNAL_TOKEN });
  if (record(confirmation) && confirmation.json('outcome') === 'CONFIRMED') flowMs.add(Date.now() - started);
}

export function handleSummary(data) {
  return { stdout: JSON.stringify(data.metrics) };
}
