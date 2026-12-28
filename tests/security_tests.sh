#!/usr/bin/env bash
# STEP 4 security tests: rate limits, normal features, and role isolation.
# Starts a temporary server with a fresh SQLite database, then runs live API tests.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

TMP_DIR="$(mktemp -d)"
if command -v cygpath >/dev/null 2>&1; then
  DB_PATH="$(cygpath -w "$TMP_DIR/security_test.db")"
else
  DB_PATH="$TMP_DIR/security_test.db"
fi
PORT="${TEST_PORT:-18080}"
BASE="http://127.0.0.1:${PORT}"
LOG_FILE="$TMP_DIR/server.log"
if echo "$(uname -s)" | grep -qi "mingw\|msys"; then
  CP="out;lib/*"
else
  CP="out:lib/*"
fi

PASS=0
FAIL=0
SERVER_PID=""

cleanup() {
  if [ -n "$SERVER_PID" ]; then
    kill "$SERVER_PID" >/dev/null 2>&1 || true
    wait "$SERVER_PID" >/dev/null 2>&1 || true
  fi
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

pass() { PASS=$((PASS + 1)); echo "PASS: $1"; }
fail() { FAIL=$((FAIL + 1)); echo "FAIL: $1"; }
check_status() {
  local name="$1" expected="$2" actual="$3"
  if [ "$actual" = "$expected" ]; then pass "$name"; else fail "$name (expected $expected, got $actual)"; fi
}

echo "Compiling Java sources..."
mkdir -p out
javac -encoding UTF-8 -cp "lib/*" -d out $(find src/main/java -name '*.java')

echo "Starting test server on port $PORT with fresh SQLite database..."
SQLITE_PATH="$DB_PATH" PORT="$PORT" java -cp "$CP" com.hospital.Server > "$LOG_FILE" 2>&1 &
SERVER_PID=$!

READY=0
for _ in $(seq 1 60); do
  if curl -sS -m 2 "$BASE/health" >/dev/null 2>&1; then READY=1; break; fi
  sleep 1
done
if [ "$READY" != "1" ]; then
  echo "Server failed to start. Log:"
  tail -80 "$LOG_FILE" || true
  exit 1
fi

TMP_DATA="$TMP_DIR/data"
mkdir -p "$TMP_DATA"

# ---------- Normal login and normal feature use ----------
PATIENT_LOGIN="$(curl -sS -c "$TMP_DATA/patient.cookies" -X POST "$BASE/api/login" \
  -H 'Content-Type: application/json' \
  -d '{"email":"patient@niramaya.health","password":"demo1234","portal":"patient"}')"
if echo "$PATIENT_LOGIN" | grep -q '"success":true'; then pass "normal patient login works"; else fail "normal patient login failed: $PATIENT_LOGIN"; fi

DOCTOR_LOGIN="$(curl -sS -c "$TMP_DATA/doctor.cookies" -X POST "$BASE/api/login" \
  -H 'Content-Type: application/json' \
  -d '{"email":"doctor@niramaya.health","password":"demo1234","portal":"admin"}')"
if echo "$DOCTOR_LOGIN" | grep -q '"success":true'; then pass "normal doctor login works"; else fail "normal doctor login failed: $DOCTOR_LOGIN"; fi

PATIENT_ID="$(echo "$PATIENT_LOGIN" | sed -nE 's/.*"patientId":"([^"]*)".*/\1/p')"
if [ -z "$PATIENT_ID" ]; then PATIENT_ID="PT100842"; fi

STATUS="$(curl -sS -o "$TMP_DATA/appts.json" -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
  -H 'X-Niramaya-Portal: patient' "$BASE/api/appointments")"
check_status "normal patient appointments API works" 200 "$STATUS"

STATUS="$(curl -sS -o "$TMP_DATA/patients.json" -w '%{http_code}' -b "$TMP_DATA/doctor.cookies" \
  -H 'X-Niramaya-Portal: doctor' "$BASE/api/patients")"
check_status "normal doctor patients API works" 200 "$STATUS"

# ---------- Role isolation and patient ownership ----------
STATUS="$(curl -sS -o /dev/null -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
  -H 'X-Niramaya-Portal: patient' "$BASE/api/patients")"
check_status "patient cannot list all patients" 403 "$STATUS"

STATUS="$(curl -sS -o /dev/null -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
  -H 'X-Niramaya-Portal: patient' "$BASE/api/admin/stats")"
check_status "patient cannot call admin stats" 403 "$STATUS"

STATUS="$(curl -sS -o /dev/null -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
  -H 'X-Niramaya-Portal: patient' "$BASE/api/ipd/admissions")"
check_status "patient cannot read IPD admissions" 403 "$STATUS"

STATUS="$(curl -sS -o /dev/null -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
  -H 'X-Niramaya-Portal: patient' "$BASE/api/lab/todays-orders")"
check_status "patient cannot read lab work queue" 403 "$STATUS"

STATUS="$(curl -sS -o /dev/null -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
  -H 'X-Niramaya-Portal: patient' -X POST "$BASE/api/prescriptions" \
  -H 'Content-Type: application/json' -d '{"patientId":"PT-NOT-MINE"}')"
check_status "patient cannot create prescriptions" 403 "$STATUS"

STATUS="$(curl -sS -o "$TMP_DATA/other-appts.json" -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
  -H 'X-Niramaya-Portal: patient' "$BASE/api/appointments?patientId=PT-NOT-MINE")"
check_status "patient appointment query does not expose another patient" 200 "$STATUS"
if grep -q '"patientId":"PT-NOT-MINE"' "$TMP_DATA/other-appts.json"; then
  fail "appointment response contains another patient ID"
else
  IDS="$(grep -o '"patientId":"[^"]*"' "$TMP_DATA/other-appts.json" | sed 's/.*:"//; s/"//' | sort -u || true)"
  if [ -z "$IDS" ] || [ "$IDS" = "$PATIENT_ID" ]; then
    pass "appointment response contains only own patient ID"
  else
    fail "appointment response contains unexpected patient IDs: $IDS"
  fi
fi

STATUS="$(curl -sS -o "$TMP_DATA/other-reports.json" -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
  -H 'X-Niramaya-Portal: patient' "$BASE/api/lab/reports?patientId=PT-NOT-MINE")"
check_status "patient lab report query does not expose another patient" 200 "$STATUS"
if grep -q '"patientId":"PT-NOT-MINE"' "$TMP_DATA/other-reports.json"; then
  fail "lab report response contains another patient ID"
else
  pass "lab report response is own-only"
fi

STATUS="$(curl -sS -o /dev/null -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
  -H 'X-Niramaya-Portal: patient' "$BASE/api/pharmacy/order-items?orderId=ORD-NOT-MINE")"
check_status "patient cannot read another patient's order items" 403 "$STATUS"

# ---------- Login limit: 5 per 15 minutes per account + IP ----------
UNIQUE_LOGIN="ratelimit_login_$(date +%s)_$$@example.com"
for i in 1 2 3 4 5; do
  curl -sS -o /dev/null -X POST "$BASE/api/login" -H 'Content-Type: application/json' \
    -d "{\"email\":\"$UNIQUE_LOGIN\",\"password\":\"wrong-password\",\"portal\":\"patient\"}"
done
LOGIN_HEADERS="$TMP_DATA/login-limit.headers"
LOGIN_BODY="$TMP_DATA/login-limit.json"
STATUS="$(curl -sS -D "$LOGIN_HEADERS" -o "$LOGIN_BODY" -w '%{http_code}' -X POST "$BASE/api/login" \
  -H 'Content-Type: application/json' \
  -d "{\"email\":\"$UNIQUE_LOGIN\",\"password\":\"wrong-password\",\"portal\":\"patient\"}")"
check_status "login limit blocks the 6th request" 429 "$STATUS"
if grep -qi '^Retry-After:' "$LOGIN_HEADERS" && grep -q 'Too many requests' "$LOGIN_BODY"; then
  pass "login 429 has Retry-After and friendly message"
else
  fail "login 429 headers/body missing expected values"
fi

# ---------- OTP / password reset limit: 3 per hour ----------
UNIQUE_OTP="ratelimit_otp_$(date +%s)_$$@example.com"
for i in 1 2 3; do
  STATUS="$(curl -sS -o /dev/null -w '%{http_code}' -X POST "$BASE/api/forgot-password" \
    -H 'Content-Type: application/json' -d "{\"email\":\"$UNIQUE_OTP\"}")"
  check_status "OTP/reset request $i allowed" 200 "$STATUS"
done
STATUS="$(curl -sS -D "$TMP_DATA/otp-limit.headers" -o "$TMP_DATA/otp-limit.json" -w '%{http_code}' \
  -X POST "$BASE/api/forgot-password" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$UNIQUE_OTP\"}")"
check_status "OTP/reset limit blocks the 4th request" 429 "$STATUS"
if grep -qi '^Retry-After:' "$TMP_DATA/otp-limit.headers" && grep -q 'Too many requests' "$TMP_DATA/otp-limit.json"; then
  pass "OTP 429 has Retry-After and friendly message"
else
  fail "OTP 429 headers/body missing expected values"
fi

# ---------- Appointment booking limit: 10 per minute per user ----------
BOOK_JSON="{\"appointmentId\":\"TK-RL-$$\",\"doctorId\":\"DOC10084\",\"doctorName\":\"Dr. Ananya Rao\",\"department\":\"Cardiology\",\"appointmentDate\":\"2027-01-15\",\"appointmentTime\":\"11:00 AM\",\"consultationType\":\"Online Consultation\"}"
FIRST_BOOK_STATUS=""
for i in $(seq 1 10); do
  STATUS="$(curl -sS -o /dev/null -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
    -H 'X-Niramaya-Portal: patient' -X POST "$BASE/api/appointments" \
    -H 'Content-Type: application/json' -d "$BOOK_JSON")"
  if [ "$i" = "1" ]; then FIRST_BOOK_STATUS="$STATUS"; fi
done
if [ "$FIRST_BOOK_STATUS" = "200" ] || [ "$FIRST_BOOK_STATUS" = "409" ]; then
  pass "normal appointment booking request reaches handler"
else
  fail "normal appointment booking request returned $FIRST_BOOK_STATUS"
fi
STATUS="$(curl -sS -D "$TMP_DATA/booking-limit.headers" -o "$TMP_DATA/booking-limit.json" -w '%{http_code}' \
  -b "$TMP_DATA/patient.cookies" -H 'X-Niramaya-Portal: patient' -X POST "$BASE/api/appointments" \
  -H 'Content-Type: application/json' -d "$BOOK_JSON")"
check_status "appointment booking limit blocks the 11th request" 429 "$STATUS"
if grep -qi '^Retry-After:' "$TMP_DATA/booking-limit.headers" && grep -q 'Too many requests' "$TMP_DATA/booking-limit.json"; then
  pass "booking 429 has Retry-After and friendly message"
else
  fail "booking 429 headers/body missing expected values"
fi

# ---------- Payment demo limit: 10 per minute per user ----------
PAY_JSON='{"orderId":"ORD-NOT-FOUND","paymentMethod":"UPI","amount":100}'
for i in $(seq 1 10); do
  STATUS="$(curl -sS -o /dev/null -w '%{http_code}' -b "$TMP_DATA/patient.cookies" \
    -H 'X-Niramaya-Portal: patient' -X POST "$BASE/api/pharmacy/pay" \
    -H 'Content-Type: application/json' -d "$PAY_JSON")"
  if [ "$STATUS" = "429" ]; then
    fail "payment request $i was limited too early"
  fi
done
STATUS="$(curl -sS -D "$TMP_DATA/payment-limit.headers" -o "$TMP_DATA/payment-limit.json" -w '%{http_code}' \
  -b "$TMP_DATA/patient.cookies" -H 'X-Niramaya-Portal: patient' -X POST "$BASE/api/pharmacy/pay" \
  -H 'Content-Type: application/json' -d "$PAY_JSON")"
check_status "payment demo limit blocks the 11th request" 429 "$STATUS"
if grep -qi '^Retry-After:' "$TMP_DATA/payment-limit.headers" && grep -q 'Too many requests' "$TMP_DATA/payment-limit.json"; then
  pass "payment 429 has Retry-After and friendly message"
else
  fail "payment 429 headers/body missing expected values"
fi

# ---------- General API limit: 100 per minute per user ----------
RECEPTION_LOGIN="$(curl -sS -c "$TMP_DATA/reception.cookies" -X POST "$BASE/api/login" \
  -H 'Content-Type: application/json' \
  -d '{"email":"reception@niramaya.health","password":"demo1234","portal":"admin"}')"
if echo "$RECEPTION_LOGIN" | grep -q '"success":true'; then pass "normal receptionist login works"; else fail "normal receptionist login failed: $RECEPTION_LOGIN"; fi
LAST_STATUS=""
for i in $(seq 1 100); do
  STATUS="$(curl -sS -o /dev/null -w '%{http_code}' -b "$TMP_DATA/reception.cookies" \
    -H 'X-Niramaya-Portal: receptionist' "$BASE/api/dashboard-stats")"
  LAST_STATUS="$STATUS"
  if [ "$STATUS" = "429" ]; then
    fail "general API limited too early at request $i"
    break
  fi
done
if [ "$LAST_STATUS" != "429" ]; then pass "general API allows first 100 requests"; fi
STATUS="$(curl -sS -D "$TMP_DATA/general-limit.headers" -o "$TMP_DATA/general-limit.json" -w '%{http_code}' \
  -b "$TMP_DATA/reception.cookies" -H 'X-Niramaya-Portal: receptionist' "$BASE/api/dashboard-stats")"
check_status "general API limit blocks the 101st request" 429 "$STATUS"
if grep -qi '^Retry-After:' "$TMP_DATA/general-limit.headers" && grep -q 'Too many requests' "$TMP_DATA/general-limit.json"; then
  pass "general 429 has Retry-After and friendly message"
else
  fail "general 429 headers/body missing expected values"
fi

# Public health endpoint stays available after limits.
STATUS="$(curl -sS -o /dev/null -w '%{http_code}' "$BASE/api/health")"
check_status "health endpoint remains available" 200 "$STATUS"

echo ""
echo "RESULT: $PASS passed, $FAIL failed"
if [ "$FAIL" -ne 0 ]; then
  echo "Server log tail:"
  tail -80 "$LOG_FILE" || true
  exit 1
fi
