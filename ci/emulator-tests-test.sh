#!/usr/bin/env bash
# Tests ci/emulator-tests.sh without an emulator: stand-ins for avdmanager, the emulator, adb and
# Gradle, and a plain file for /dev/kvm. Needs bash and coreutils only.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
sdk=$work/sdk
mkdir -p "$sdk/cmdline-tools/latest/bin" "$sdk/emulator" "$sdk/platform-tools" "$work/bin"
touch "$work/kvm"
sed "s|^kvm=/dev/kvm$|kvm=$work/kvm|" "$here/emulator-tests.sh" > "$work/step.sh"
grep -qx "kvm=$work/kvm" "$work/step.sh"

cat > "$sdk/cmdline-tools/latest/bin/avdmanager" <<'S'
#!/bin/sh
echo "avdmanager $*" >> "$FAKE/calls"
S
cat > "$sdk/emulator/emulator" <<'S'
#!/bin/sh
echo "emulator $*" >> "$FAKE/calls"
echo "INFO | Increasing RAM size to 1MB"
[ "${FAKE_CASE:-}" != no-boot ] || { echo 'panic: no system image'; exit 1; }
echo $$ > "$FAKE/emulator.pid"
exec sleep 120
S
cat > "$sdk/platform-tools/adb" <<'S'
#!/bin/sh
echo "adb $*" >> "$FAKE/calls"
case "$*" in
  wait-for-device) [ "${FAKE_CASE:-}" != no-boot ] ;;
  'shell getprop sys.boot_completed') printf '1\r\n' ;;
  'shell cat /proc/meminfo') printf 'MemTotal: 2000000 kB\r\n' ;;
  *'emu kill') kill "$(cat "$FAKE/emulator.pid")" ;;
esac
S
cat > "$work/bin/gradle" <<'S'
#!/bin/sh
echo "gradle $*" >> "$FAKE/calls"
case "$*" in *connectedDebugAndroidTest) ;; *) exit 0 ;; esac
out='app/build/outputs/androidTest-results/connected/debug'
[ ! -e "$out" ] || { echo 'stale results were left'; exit 9; }
case "${FAKE_CASE:-}" in
  no-tests) exit 0 ;;
  died) kill -9 "$(cat "$FAKE/emulator.pid")" ;;
esac
mkdir -p "$out"
{
  echo '<testsuite name="x">'
  case "${FAKE_CASE:-}" in
    empty) ;;
    skipped) echo '<testcase name="a" classname="A"><skipped/></testcase>' ;;
    failed) echo '<testcase name="a" classname="A"><failure>no</failure></testcase>' ;;
    *) printf '%s' '<testcase name="a" classname="A"/><testcase name="b" classname="A"><skipped /></testcase>' ;;
  esac
  echo '</testsuite>'
} > "$out/TEST-qits(AVD) - 17-_app-.xml"
[ "${FAKE_CASE:-}" != failed ]
S
chmod +x "$sdk/cmdline-tools/latest/bin/avdmanager" "$sdk/emulator/emulator" "$sdk/platform-tools/adb" "$work/bin/gradle"

failures=0
fail() { echo "FAIL: $1"; sed 's/^/  | /' "$work/$name/log"; failures=$((failures + 1)); }
# run <case> <expected exit code> <text the log must hold>
run() {
  name=$1
  mkdir -p "$work/$name/tree/target/surefire-reports" "$work/$name/tree/app/build/outputs/androidTest-results/connected/debug"
  # An earlier run's results, which must not count.
  echo '<testsuite><testcase name="old"/></testsuite>' | tee "$work/$name/tree/target/surefire-reports/TEST-connectedDebugAndroidTest-7.xml" \
    > "$work/$name/tree/app/build/outputs/androidTest-results/connected/debug/TEST-old.xml"
  code=0
  (cd "$work/$name/tree" && env FAKE="$work/$name" FAKE_CASE="$name" PATH="$work/bin:$PATH" ANDROID_HOME="$sdk" \
    QITS_RELEASE_ROOT="$work/$name/root" QITS_GRADLE_INIT=/init.kts QITS_DOMAIN=example.test \
    bash "$work/step.sh") > "$work/$name/log" 2>&1 || code=$?
  [ "$code" = "$2" ] || fail "$name exited $code, not $2"
  grep -qF -- "$3" "$work/$name/log" || fail "$name did not say: $3"
  [ -z "$(ls -A "$work/$name/root/state/emulator")" ] || fail "$name left its directory on the volume"
  if [ -f "$work/$name/emulator.pid" ] && kill -0 "$(cat "$work/$name/emulator.pid")" 2>/dev/null; then fail "$name left the emulator running"; fi
}

run ok 0 '2 instrumented test(s), 1 skipped'
[ "$(cd "$work/ok/tree/target/surefire-reports" && echo *)" = TEST-connectedDebugAndroidTest-1.xml ] || fail "ok did not leave exactly its own report"
[ "$(tail -n 1 "$work/ok/log")" = 'the emulator stopped' ] || fail "ok did not stop the emulator cleanly"
grep -qF -- '-memory 2048 -lowram ' "$work/ok/calls" || fail "ok started another emulator"
[ "$(grep -oE '^emulator|assembleDebugAndroidTest|connectedDebugAndroidTest' "$work/ok/calls" | tr '\n' ' ')" = 'assembleDebugAndroidTest emulator connectedDebugAndroidTest ' ] \
  || fail "ok did not build before the emulator started"
run no-tests 1 'no instrumented test ran'
run empty 1 'no instrumented test ran'
run skipped 1 'no instrumented test ran'
run failed 1 'connectedDebugAndroidTest failed'
[ -f "$work/failed/tree/target/surefire-reports/TEST-connectedDebugAndroidTest-1.xml" ] || fail "failed copied no report"
run died 1 'the emulator died before the tests ended'
run no-boot 1 'panic: no system image'
[ "$failures" = 0 ] || exit 1
echo "ci/emulator-tests.sh: 7 cases passed"
