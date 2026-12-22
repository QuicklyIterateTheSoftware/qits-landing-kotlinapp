#!/usr/bin/env bash
# The release's `emulator tests` step (.config/qits/release-steps.yml): runs app/src/androidTest on a
# headless emulator. It replaces the android-app archetype's script, and differs from it in this
# (qits-4376):
#   - It fails when no instrumented test ran, or when the emulator died before the tests ended.
#   - Gradle builds both APKs before the emulator starts, so the compiler's memory is gone by then;
#     beside the emulator Gradle only installs and runs them, in a small heap.
#   - -lowram: without it the emulator raises -memory to its own minimum for the API level.
#   - The emulator is stopped as soon as the tests end, and the log says who used the memory.
# ci/emulator-tests-test.sh tests it with stand-ins for the SDK and Gradle.
set -eu

: "${QITS_GRADLE_INIT:?the prologue wrote no Gradle init script}"
: "${ANDROID_HOME:?the image sets no ANDROID_HOME}"
system_image='system-images;android-37.0;google_apis;x86_64'
serial=emulator-5554
kvm=/dev/kvm
results=app/build/outputs/androidTest-results/connected
reports=target/surefire-reports
if [ ! -r "$kvm" ] || [ ! -w "$kvm" ]; then
  echo "$kvm is missing or not read- and writable by $(id -un) (release.yml requires kvm, so the target should report it)" >&2
  exit 1
fi

# The AVD goes on the volume: its disk images take gigabytes. A killed step leaves its directory;
# the next one removes those older than a day.
emu_parent=${QITS_RELEASE_ROOT:?this step was told no QITS_RELEASE_ROOT}/state/emulator
mkdir -p -- "$emu_parent"
find "$emu_parent" -mindepth 1 -maxdepth 1 -type d -name 'run.*' -mmin +1440 -exec rm -rf -- {} + 2>/dev/null || true
emu_root=$(mktemp -d "$emu_parent/run.XXXXXX")
emu_log=$emu_root/emulator.log
export ANDROID_USER_HOME="$emu_root/home" ANDROID_EMULATOR_HOME="$emu_root/home" ANDROID_AVD_HOME="$emu_root/avd" ANDROID_SERIAL="$serial"
mkdir -p -- "$ANDROID_USER_HOME" "$ANDROID_AVD_HOME"
adb=$ANDROID_HOME/platform-tools/adb
emu_pid=

emulator_runs() { [ -n "$emu_pid" ] && kill -0 "$emu_pid" 2>/dev/null; }

stop_emulator() {
  if emulator_runs; then
    timeout 10 "$adb" -s "$serial" emu kill >/dev/null 2>&1 || true
    for _ in $(seq 20); do
      emulator_runs || break
      sleep 1
    done
    if emulator_runs; then
      echo "the emulator did not stop within 20 s: killing it"
      kill -9 "$emu_pid" 2>/dev/null || true
    else
      echo "the emulator stopped"
    fi
  fi
  emu_pid=
  timeout 10 "$adb" kill-server >/dev/null 2>&1 || true
}

cleanup() {
  stop_emulator
  rm -rf -- "$emu_root"
}
trap cleanup EXIT
trap 'exit 143' TERM INT

emulator_failed() {
  echo "$1; the emulator's log ends:" >&2
  tail -n 60 "$emu_log" >&2 || true
  exit 1
}

# The processes that hold 50 MB or more, largest first: "memory <when>: <MB> MB <name>".
memory_report() {
  for status in /proc/[0-9]*/status; do
    awk '/^Name:/ { name = $2 } /^VmRSS:/ { mb = int($2 / 1024) } END { if (mb >= 50) print mb, "MB", name }' "$status" 2>/dev/null || true
  done | sort -rn | sed "s/^/memory $1: /"
}

run_gradle() {
  # In-process Kotlin: a Kotlin daemon would stay beside the emulator.
  JAVA_HOME=/opt/jdk-21 gradle --no-daemon -I "$QITS_GRADLE_INIT" \
    -Pqits.domain="$QITS_DOMAIN" -Pqits.versionName=qa -Pqits.versionCode=1 \
    -Pkotlin.compiler.execution.strategy=in-process "$@"
}

run_gradle assembleDebug assembleDebugAndroidTest

echo no | JAVA_HOME=/opt/jdk-21 "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd \
  --name qits --package "$system_image" --force
"$ANDROID_HOME/emulator/emulator" -avd qits -port 5554 -memory 2048 -lowram \
  -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -accel on \
  > "$emu_log" 2>&1 &
emu_pid=$!
# Boot within 300 s. adb wait-for-device is asked in short turns, so an emulator that died is seen
# at once.
started=$(date +%s)
deadline=$((started + 300))
until timeout 5 "$adb" wait-for-device; do
  emulator_runs || emulator_failed "the emulator exited before adb saw it"
  [ "$(date +%s)" -lt "$deadline" ] || emulator_failed "adb saw no device within 300 s"
done
until [ "$(timeout 10 "$adb" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do
  emulator_runs || emulator_failed "the emulator exited before it booted"
  [ "$(date +%s)" -lt "$deadline" ] || emulator_failed "the emulator did not boot within 300 s"
  sleep 5
done
echo "the emulator booted in $(($(date +%s) - started)) s"
grep -i 'ram size' "$emu_log" || true
echo "the guest's $(timeout 10 "$adb" shell cat /proc/meminfo 2>/dev/null | tr -d '\r' | grep MemTotal || echo 'MemTotal is unknown')"
memory_report "after the boot"

# The worktree outlives a step: results of an earlier run must not count as this one's.
rm -rf -- "$results"
rm -f -- "$reports"/TEST-connectedDebugAndroidTest-*.xml
status=0
run_gradle -Dorg.gradle.jvmargs='-Xmx1g -Dfile.encoding=UTF-8' connectedDebugAndroidTest || status=$?
died=
emulator_runs || died=1
memory_report "after the tests"

# The JUnit XML goes where `submit reports` collects it, also when a test failed. AGP names a file
# after the device, with spaces, so each is copied under a name of its own.
mkdir -p "$reports"
copied=0 tests=0 skipped=0
if [ -d "$results" ]; then
  while IFS= read -r -d '' report; do
    copied=$((copied + 1))
    cp -- "$report" "$reports/TEST-connectedDebugAndroidTest-$copied.xml"
    tests=$((tests + $(grep -o '<testcase[ >]' "$report" | wc -l)))
    skipped=$((skipped + $(grep -oE '<skipped[ />]' "$report" | wc -l)))
  done < <(find "$results" -type f -name 'TEST-*.xml' -print0 | sort -z)
fi
echo "copied $copied JUnit report(s) from $results to $reports: $tests instrumented test(s), $skipped skipped"

[ -z "$died" ] || emulator_failed "the emulator died before the tests ended"
if [ "$status" -ne 0 ]; then
  echo "connectedDebugAndroidTest failed; the emulator's log ends:" >&2
  tail -n 30 "$emu_log" >&2 || true
  exit "$status"
fi
if [ "$((tests - skipped))" -lt 1 ]; then
  echo "no instrumented test ran: app/src/androidTest holds none, or all were filtered or skipped" >&2
  exit 1
fi
stop_emulator
