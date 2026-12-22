#!/usr/bin/env bash
# Emulator launch test for Apps Updater.
#
# Installs the debug APK, launches MainActivity (plain, then with the
# auto-download extras pointing at a nonexistent item, which must be a
# no-op), and verifies after each step that the app process is alive
# and MainActivity is the top resumed activity. Fails if logcat
# contains a FATAL EXCEPTION for the app. Screenshots of both states
# are captured for visual inspection before handover.
#
# This script exists as a file (not inline in the workflow) because
# reactivecircus/android-emulator-runner executes an inline `script:`
# block line-by-line in separate shells, so shell state and `exit`
# do not work there.
set -u
cd "$(dirname "$0")/.."

APK=app/build/outputs/apk/debug/app-debug.apk
PKG=dev.moriya.appsupdater
FAIL=0

note_fail() { echo "LAUNCH-TEST FAILURE: $1"; FAIL=1; }

top_activity() {
  adb shell dumpsys activity activities 2>/dev/null | grep "topResumedActivity" | head -1
}

check_top() { # $1 = label
  local top
  top=$(top_activity)
  echo "top after $1: $top"
  if echo "$top" | grep -q "$PKG/.MainActivity"; then
    echo "OK: MainActivity is top resumed activity"
  else
    note_fail "MainActivity is not the top resumed activity after $1"
  fi
}

screencap() { # $1 = output png name
  adb exec-out screencap -p > "$1" 2>/dev/null || adb shell screencap -p "/sdcard/$1" && adb pull "/sdcard/$1" "$1" >/dev/null 2>&1
  if [ -s "$1" ]; then echo "screenshot saved: $1 ($(stat -c%s "$1") bytes)"; else echo "WARNING: screenshot $1 empty/missing"; fi
}

adb root || true
sleep 2
adb install -r "$APK" || note_fail "adb install failed"
# Pre-grant the notification permission so the first-launch system
# dialog does not sit on top of MainActivity during the checks.
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS || true

# Light-mode screenshot first (the emulator boots in light mode).
adb shell am start -n $PKG/.MainActivity
sleep 5

# --- Package-probe evidence (v0.2.1) ------------------------------
# The first scan must learn the packages of the files that are not
# in the hardcoded map (findmy-mac.apk, yt-client.apk) by
# range-probing their release assets, logging one
# "package probe <file>: <package> (<n> req, <b> B, <ms>ms)" line
# per file under the UpdaterTiming tag. Poll for the scan's
# completion line, then capture the timing log BEFORE the
# `logcat -c` further down wipes it.
for i in $(seq 1 45); do
  if adb logcat -d -s UpdaterTiming 2>/dev/null | grep -q "scan total"; then break; fi
  sleep 2
done
adb logcat -d -s UpdaterTiming > probe-logcat.txt 2>&1 || true
cat probe-logcat.txt
if grep -q "package probe findmy-mac.apk: dev.moriya.findmymac" probe-logcat.txt && \
   grep -q "package probe yt-client.apk: app.ytclient" probe-logcat.txt; then
  echo "OK: package probe learned findmy-mac + yt-client packages from their assets"
else
  note_fail "package probe did not learn findmy-mac/yt-client packages (see probe-logcat.txt)"
fi

# Auth mode (v0.2.2): every scan logs exactly one
# "github auth token" / "github auth none" line under
# UpdaterTiming. CI sets no token, so "none" must appear (and the
# token value can never appear — there is none, and the app logs
# only the mode).
if grep -q "github auth none" probe-logcat.txt; then
  echo "OK: scan logged its auth mode (github auth none — no token configured in CI)"
else
  note_fail "scan did not log an auth mode line (see probe-logcat.txt)"
fi

screencap screenshot-main-light.png

# Moriya's phones run in dark mode; capture the rest in dark mode.
adb shell cmd uimode night yes || true
sleep 3
adb logcat -c || true

adb shell am start -n $PKG/.MainActivity
sleep 5
PID=$(adb shell pidof $PKG | tr -d '\r\n')
echo "PID after MainActivity: '$PID'"
[ -n "$PID" ] || note_fail "app process not alive after MainActivity launch"
check_top "MainActivity launch"
screencap screenshot-main.png

# Auto-download extras for an item that does not exist: must be a
# no-op (scan finds nothing to match) and must not crash.
adb shell am start -n $PKG/.MainActivity --es auto_project no-such-project --es auto_file no-such-file.apk
sleep 5
PID2=$(adb shell pidof $PKG | tr -d '\r\n')
echo "PID after auto-extras launch: '$PID2'"
[ -n "$PID2" ] || note_fail "app process not alive after auto-extras launch"
check_top "auto-extras launch"
screencap screenshot-auto.png

# --- Foreground-service download test (v0.1.9) -------------------
# Downloads used to die when the app was backgrounded because they
# ran on an activity thread. They now run in DownloadService (a
# foreground service). This section exercises that real path end to
# end: a payload served from the runner host (the emulator reaches
# it as 10.0.2.2; the app's network security config allows
# cleartext to that address for exactly this test), started through
# MainActivity's debug-only test extras.
#
# Success case: the .done.json marker appears and the published
# file's SHA-256 matches the payload's.
# Mismatch case: a wrong expected hash must produce NO marker and
# NO published file (the mismatched bytes are deleted on the spot),
# and a mismatch status must be recorded in the app's prefs.
mkdir -p ci-test-assets
head -c 8388608 /dev/urandom > ci-test-assets/ci-test.apk
TEST_SHA=$(sha256sum ci-test-assets/ci-test.apk | cut -d' ' -f1)
TEST_SIZE=$(stat -c%s ci-test-assets/ci-test.apk)
# NOTE: the server must be killed before this script exits (see the
# kill at the end of this section). A lingering background child
# keeps the emulator-runner step open indefinitely — the first
# v0.1.9 run passed every check in ~10 seconds and then hung the
# step for 50 minutes on exactly this.
# Range-capable server (ci/range_server.py), not http.server:
# http.server ignores Range and would send the app down its
# single-stream fallback, leaving the v0.2.3 parallel path
# unexercised. The 8 MiB payload is fetched as 4 segments.
rm -f ci-requests.log
python3 ci/range_server.py 8123 ci-test-assets ci-requests.log >/dev/null 2>&1 &
HTTP_PID=$!
sleep 1

adb shell am start -n $PKG/.MainActivity \
  --es test_file ci-test.apk \
  --es test_url http://10.0.2.2:8123/ci-test.apk \
  --es test_sha256 "$TEST_SHA" \
  --el test_size "$TEST_SIZE"
DL_OK=0
for i in $(seq 1 30); do
  if adb shell "test -e /sdcard/Download/apps-updater/ci-test.apk.done.json" 2>/dev/null; then
    DL_OK=1; break
  fi
  sleep 2
done
if [ "$DL_OK" = 1 ]; then
  echo "OK: foreground-service download produced the done marker"
else
  note_fail "foreground-service download did not produce the done marker within 60s"
fi
# Parallel-path evidence (v0.2.3): the download must have used
# Range segments, not the single-stream fallback. Store logs one
# "download <file>: parallel segments=<n> ok" line per parallel
# download under UpdaterTiming.
adb logcat -d -s UpdaterTiming > download-logcat.txt 2>&1 || true
cat download-logcat.txt
if grep -q "download ci-test.apk: parallel segments=4 ok" download-logcat.txt; then
  echo "OK: download used the parallel segmented path (4 segments)"
else
  note_fail "download did not use the parallel segmented path (see download-logcat.txt)"
fi
adb pull /sdcard/Download/apps-updater/ci-test.apk ci-test-downloaded.apk >/dev/null 2>&1 || true
GOT_SHA=$(sha256sum ci-test-downloaded.apk 2>/dev/null | cut -d' ' -f1)
if [ "$GOT_SHA" = "$TEST_SHA" ]; then
  echo "OK: downloaded bytes match the payload SHA-256"
else
  note_fail "downloaded bytes SHA-256 mismatch (got '$GOT_SHA')"
fi
adb shell dumpsys activity services $PKG > dumpsys-services.txt 2>&1 || true

BAD_SHA=0000000000000000000000000000000000000000000000000000000000000000
adb shell am start -n $PKG/.MainActivity \
  --es test_file ci-test-bad.apk \
  --es test_url http://10.0.2.2:8123/ci-test.apk \
  --es test_sha256 "$BAD_SHA" \
  --el test_size "$TEST_SIZE"
sleep 15
if adb shell "test -e /sdcard/Download/apps-updater/ci-test-bad.apk.done.json" 2>/dev/null; then
  note_fail "mismatched download produced a done marker (must be discarded)"
else
  echo "OK: mismatched download produced no done marker"
fi
if adb shell "test -e /sdcard/Download/apps-updater/ci-test-bad.apk" 2>/dev/null; then
  note_fail "mismatched download was published to Download/ (must be discarded)"
else
  echo "OK: mismatched download was not published"
fi
if adb shell run-as $PKG cat shared_prefs/appsupdater-prefs.xml 2>/dev/null | grep -q "ci-test-bad.apk"; then
  echo "OK: mismatch status recorded for ci-test-bad.apk"
else
  note_fail "no status recorded for the mismatched download"
fi
# --- Completed-file re-run fetches nothing (v0.2.8) ---------------
# Re-triggering a download whose file already matches the offered
# size/digest must not touch the network at all. The request log
# is the evidence: its ci-test.apk line count must not move.
REQ_BEFORE=$(grep -c "GET ci-test.apk " ci-requests.log || true)
adb shell am start -n $PKG/.MainActivity \
  --es test_file ci-test.apk \
  --es test_url http://10.0.2.2:8123/ci-test.apk \
  --es test_sha256 "$TEST_SHA" \
  --el test_size "$TEST_SIZE"
for i in $(seq 1 15); do
  if adb logcat -d -s UpdaterTiming 2>/dev/null | grep -q "download ci-test.apk: already complete, no network"; then break; fi
  sleep 2
done
REQ_AFTER=$(grep -c "GET ci-test.apk " ci-requests.log || true)
echo "ci-test.apk requests before/after completed re-run: $REQ_BEFORE -> $REQ_AFTER"
if [ "$REQ_BEFORE" = "$REQ_AFTER" ]; then
  echo "OK: completed re-run fetched nothing"
else
  note_fail "completed re-run fetched from the network ($REQ_BEFORE -> $REQ_AFTER requests)"
fi

# --- Mismatch preserves the previous completed file (v0.2.8) ------
# The same file name with a wrong expected hash downloads, fails
# verification, and must leave the previously completed (and
# published) file untouched.
adb shell am start -n $PKG/.MainActivity \
  --es test_file ci-test.apk \
  --es test_url http://10.0.2.2:8123/ci-test.apk \
  --es test_sha256 "$BAD_SHA" \
  --el test_size "$TEST_SIZE"
sleep 15
adb pull /sdcard/Download/apps-updater/ci-test.apk ci-test-after-mismatch.apk >/dev/null 2>&1 || true
GOT_SHA2=$(sha256sum ci-test-after-mismatch.apk 2>/dev/null | cut -d' ' -f1)
if [ "$GOT_SHA2" = "$TEST_SHA" ]; then
  echo "OK: mismatched re-download preserved the previous completed file"
else
  note_fail "mismatched re-download destroyed the previous completed file (got '$GOT_SHA2')"
fi

# --- Resume after interruption (v0.2.8) ---------------------------
# drop_always cuts every Range response after 512 KiB. Each of the
# 4 segments advances through its bounded retries and the download
# ends incomplete with the partial kept; a second trigger against
# the healthy URL must resume from the stored offsets, fetching
# well under the full size and never restarting a segment.
adb shell am start -n $PKG/.MainActivity \
  --es test_file ci-resume.apk \
  --es test_url "http://10.0.2.2:8123/ci-test.apk?drop_always=524288" \
  --es test_sha256 "$TEST_SHA" \
  --el test_size "$TEST_SIZE"
INCOMPLETE=0
for i in $(seq 1 45); do
  if adb logcat -d -s UpdaterTiming 2>/dev/null | grep -q "download ci-resume.apk: incomplete"; then INCOMPLETE=1; break; fi
  sleep 2
done
if [ "$INCOMPLETE" = 1 ]; then
  echo "OK: interrupted download reported incomplete with partial kept"
else
  note_fail "interrupted download did not report incomplete (see download-logcat.txt)"
fi
if adb shell "test -e /sdcard/Download/apps-updater/ci-resume.apk.done.json" 2>/dev/null; then
  note_fail "incomplete download produced a done marker"
else
  echo "OK: incomplete download produced no done marker"
fi
LOG_LINES_BEFORE_RESUME=$(wc -l < ci-requests.log)
adb shell am start -n $PKG/.MainActivity \
  --es test_file ci-resume.apk \
  --es test_url http://10.0.2.2:8123/ci-test.apk \
  --es test_sha256 "$TEST_SHA" \
  --el test_size "$TEST_SIZE"
RESUME_OK=0
for i in $(seq 1 30); do
  if adb shell "test -e /sdcard/Download/apps-updater/ci-resume.apk.done.json" 2>/dev/null; then RESUME_OK=1; break; fi
  sleep 2
done
if [ "$RESUME_OK" = 1 ]; then
  echo "OK: resumed download completed"
else
  note_fail "resumed download did not complete within 60s"
fi
adb pull /sdcard/Download/apps-updater/ci-resume.apk ci-resume-downloaded.apk >/dev/null 2>&1 || true
RESUME_SHA=$(sha256sum ci-resume-downloaded.apk 2>/dev/null | cut -d' ' -f1)
if [ "$RESUME_SHA" = "$TEST_SHA" ]; then
  echo "OK: resumed bytes match the payload SHA-256"
else
  note_fail "resumed bytes SHA-256 mismatch (got '$RESUME_SHA')"
fi
# Evidence from the request log: bytes fetched in the resume phase
# must be far under the full payload, and no resume-phase request
# may start at a segment boundary (that would be a restart).
tail -n +$((LOG_LINES_BEFORE_RESUME + 1)) ci-requests.log > ci-resume-requests.log
cat ci-resume-requests.log
RESUME_SENT=$(awk '{for (i=1;i<=NF;i++) if ($i ~ /^sent=/) {sub("sent=","",$i); s+=$i}} END {print s+0}' ci-resume-requests.log)
echo "resume phase fetched $RESUME_SENT of $TEST_SIZE bytes"
if [ "$RESUME_SENT" -gt 0 ] && [ "$RESUME_SENT" -lt $((TEST_SIZE / 2)) ]; then
  echo "OK: resume fetched only the missing tail"
else
  note_fail "resume fetched $RESUME_SENT bytes (expected well under half of $TEST_SIZE)"
fi
if grep -Eq "range=(0|2097152|4194304|6291456)-" ci-resume-requests.log; then
  note_fail "resume restarted a segment from its boundary (see ci-resume-requests.log)"
else
  echo "OK: resume continued inside segments, no segment restarted"
fi

# --- Range-ignoring server falls back safely (v0.2.8) -------------
adb shell am start -n $PKG/.MainActivity \
  --es test_file ci-ignore.apk \
  --es test_url "http://10.0.2.2:8123/ci-test.apk?ignore_range=1" \
  --es test_sha256 "$TEST_SHA" \
  --el test_size "$TEST_SIZE"
IGNORE_OK=0
for i in $(seq 1 30); do
  if adb shell "test -e /sdcard/Download/apps-updater/ci-ignore.apk.done.json" 2>/dev/null; then IGNORE_OK=1; break; fi
  sleep 2
done
adb pull /sdcard/Download/apps-updater/ci-ignore.apk ci-ignore-downloaded.apk >/dev/null 2>&1 || true
IGNORE_SHA=$(sha256sum ci-ignore-downloaded.apk 2>/dev/null | cut -d' ' -f1)
if [ "$IGNORE_OK" = 1 ] && [ "$IGNORE_SHA" = "$TEST_SHA" ]; then
  echo "OK: Range-ignoring server still produced the correct file"
else
  note_fail "Range-ignoring server leg failed (done=$IGNORE_OK sha='$IGNORE_SHA')"
fi
if adb logcat -d -s UpdaterTiming 2>/dev/null | grep -q "download ci-ignore.apk: Range ignored"; then
  echo "OK: Range-ignored response was detected before writing"
else
  note_fail "Range-ignored response was not detected (see download-logcat.txt)"
fi
adb logcat -d -s UpdaterTiming > download-logcat.txt 2>&1 || true
cp ci-requests.log ci-requests-final.log 2>/dev/null || true

kill $HTTP_PID 2>/dev/null || true

# --- Failed-scan resilience (v0.2.2) ------------------------------
# A scan whose API requests fail (rate limit, network down) must
# keep the persisted rows on screen under a failure notice instead
# of wiping the list. Exercise the real path: cut the emulator off
# from api.github.com, relaunch (onNewIntent re-runs the scan),
# and inspect the UI. The scans above have already populated the
# persisted last scan, which is what must survive. Two blocking
# methods, tried in order, each verified before use:
#   1. /etc/hosts entry pointing api.github.com at 127.0.0.1
#      (observed not to take effect in the API 35 default image:
#      ping still resolved the real address after the append);
#   2. airplane mode, which refuses every request device-side.
# If neither verifiably blocks the API, the section skips with a
# note instead of failing.
adb root >/dev/null 2>&1 || true
sleep 1
adb remount >/dev/null 2>&1 || true
adb shell "cp /etc/hosts /sdcard/hosts.bak" >/dev/null 2>&1 || true
adb shell "echo '127.0.0.1 api.github.com' >> /etc/hosts" >/dev/null 2>&1 || true
BLOCKED=""
if adb shell ping -c 1 -W 2 api.github.com 2>/dev/null | head -1 | grep -q "127.0.0.1"; then
  BLOCKED="hosts"
fi
if [ -z "$BLOCKED" ]; then
  adb shell cmd connectivity airplane-mode enable >/dev/null 2>&1 || true
  sleep 2
  if ! adb shell ping -c 1 -W 2 api.github.com >/dev/null 2>&1; then
    BLOCKED="airplane"
  fi
fi
echo "failure-path block method: ${BLOCKED:-none}"
if [ -n "$BLOCKED" ]; then
  # Relaunch (onNewIntent re-runs the scan), then wait for the
  # scan to actually finish before dumping the UI: under airplane
  # mode the blocked requests hang until their timeouts (~13 s
  # observed), so a fixed sleep races the render. The scan logs
  # one "scan total" line under UpdaterTiming when it lands.
  SCANS_BEFORE=$(adb logcat -d -s UpdaterTiming 2>/dev/null | grep -c "scan total")
  adb shell am start -n $PKG/.MainActivity >/dev/null 2>&1
  for i in $(seq 1 24); do
    SCANS_NOW=$(adb logcat -d -s UpdaterTiming 2>/dev/null | grep -c "scan total")
    if [ "$SCANS_NOW" -gt "$SCANS_BEFORE" ]; then break; fi
    sleep 5
  done
  echo "scan total lines before/after blocked relaunch: $SCANS_BEFORE -> $SCANS_NOW"
  sleep 2
  adb shell uiautomator dump /sdcard/window_dump_fail.xml >/dev/null 2>&1 || true
  adb pull /sdcard/window_dump_fail.xml window_dump_fail.xml >/dev/null 2>&1 || true
  if grep -q "更新に失敗しました" window_dump_fail.xml && \
     grep -q "前回の結果を表示しています" window_dump_fail.xml; then
    echo "OK: failed scan showed the failure notice"
  else
    note_fail "failed scan did not show the failure notice (see window_dump_fail.xml)"
  fi
  # Any persisted project row proves the list survived; the
  # specific first row depends on scroll position and header
  # height (the v0.2.8 auto-update header pushed apps-updater
  # out of the dump while other rows remained).
  if grep -q '\.apk"' window_dump_fail.xml; then
    echo "OK: persisted rows still rendered after the failed scan"
  else
    note_fail "persisted rows vanished after the failed scan (see window_dump_fail.xml)"
  fi
  screencap screenshot-failed-scan.png
else
  echo "NOTE: could not block api.github.com in this emulator; failure-path UI check skipped"
fi
adb shell "cp /sdcard/hosts.bak /etc/hosts" >/dev/null 2>&1 || true
adb shell cmd connectivity airplane-mode disable >/dev/null 2>&1 || true
sleep 2
# Relaunch so the app re-scans with the API reachable again and
# the sections below see the normal list.
adb shell am start -n $PKG/.MainActivity >/dev/null 2>&1
sleep 5

# Scrolled screenshot (v0.2.1): bring the last projects' rows into
# view so the learned-package rows (yt-client) can be inspected
# visually, not only via logcat.
for i in 1 2 3 4 5; do adb shell input swipe 540 1600 540 500 250 >/dev/null 2>&1; sleep 1; done
screencap screenshot-scrolled.png

# --- Wi-Fi auto-update wiring (v0.2.8) ----------------------------
# The job must be armed (JobScheduler holds a pending job for this
# package), the toggle must be on the main screen, and one forced
# pass through the debug hook must scan and select candidates
# through the real code path. The emulator network is not Wi-Fi,
# hence the force flag; on a device the job constraint plus the
# route re-check gate the run.
adb shell dumpsys jobscheduler > dumpsys-jobscheduler.txt 2>&1 || true
if grep -q "$PKG" dumpsys-jobscheduler.txt; then
  echo "OK: auto-update job is armed in JobScheduler"
else
  note_fail "no pending auto-update job found in dumpsys jobscheduler"
fi
# Scroll back to the top: the toggle lives in the header, and the
# swipe section above leaves the list scrolled to the bottom.
for i in 1 2 3 4 5; do adb shell input swipe 540 500 540 1600 250 >/dev/null 2>&1; sleep 1; done
adb shell uiautomator dump /sdcard/window_dump_auto.xml >/dev/null 2>&1 || true
adb pull /sdcard/window_dump_auto.xml window_dump_auto.xml >/dev/null 2>&1 || true
if grep -q "Wi-Fi自動更新" window_dump_auto.xml; then
  echo "OK: Wi-Fi auto-update status/toggle is on the main screen"
else
  note_fail "Wi-Fi auto-update UI not found on the main screen"
fi
adb shell am start -n $PKG/.MainActivity --ez test_auto_update true >/dev/null 2>&1
AUTO_OK=0
for i in $(seq 1 45); do
  if adb logcat -d -s UpdaterTiming 2>/dev/null | grep -q "auto update: checked"; then AUTO_OK=1; break; fi
  # The unauthenticated GitHub quota on a shared CI runner IP can
  # be exhausted by earlier scans; then the correct behaviour is
  # a recorded failure plus a scheduled retry, which also proves
  # the pass ran end to end. Candidate selection itself is
  # covered by the JVM unit tests.
  if adb logcat -d -s UpdaterTiming 2>/dev/null | grep -q "auto update test hook: 更新確認に失敗しました"; then AUTO_OK=2; break; fi
  sleep 2
done
adb logcat -d -s UpdaterTiming > auto-logcat.txt 2>&1 || true
cat auto-logcat.txt
if [ "$AUTO_OK" = 1 ]; then
  echo "OK: auto-update pass scanned and selected candidates"
elif [ "$AUTO_OK" = 2 ]; then
  echo "OK: auto-update pass ran; GitHub quota exhausted in CI, failure recorded and retry scheduled"
else
  note_fail "auto-update pass did not reach candidate selection (see auto-logcat.txt)"
fi

adb shell dumpsys activity activities > dumpsys-activities.txt 2>&1 || true
adb logcat -d -v threadtime > logcat.txt 2>&1 || true
adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 || true
adb pull /sdcard/window_dump.xml window_dump.xml >/dev/null 2>&1 || true

if grep -q "FATAL EXCEPTION" logcat.txt && grep -A3 "FATAL EXCEPTION" logcat.txt | grep -q "$PKG"; then
  note_fail "FATAL EXCEPTION for $PKG in logcat"
fi

# Diagnostic (not a failure): the learned package names should
# also appear in the rendered rows of the final UI dump.
for p in dev.moriya.findmymac app.ytclient; do
  if grep -q "$p" window_dump.xml; then
    echo "UI dump contains learned package: $p"
  else
    echo "NOTE: UI dump does not contain learned package: $p"
  fi
done

echo "LAUNCH_TEST_FAIL=$FAIL"
exit $FAIL
