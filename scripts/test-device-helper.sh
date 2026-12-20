#!/usr/bin/env bash
set -euo pipefail
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cp "$(dirname "$0")/device-smoke.sh" "$tmp/DEVICE-SMOKE.sh"
echo apk > "$tmp/PocketAI-4.5.0-engine-androidTest.apk"
cat > "$tmp/adb" <<'MOCK'
#!/usr/bin/env bash
case "$*" in
    "shell date "*) echo 1797800000 ;;
    "shell am instrument "*)
        if [[ "$MODE" != skip ]]; then echo "INSTRUMENTATION_STATUS: pocketai_backend=$MODE"; fi
        echo 'OK (1 test)' ;;
    logcat*) echo "Requested: Vulkan; active: Vulkan + CPU" ;;
esac
MOCK
chmod +x "$tmp/adb"
export PATH="$tmp:$PATH"
check() {
    local expected=$1 status=0
    export MODE=$2
    shift 2
    bash "$tmp/DEVICE-SMOKE.sh" --device-model /sdcard/model.gguf "$@" >/dev/null 2>&1 || status=$?
    [[ $expected == "$status" ]] || { echo "$MODE: expected $expected, got $status"; exit 1; }
}
check 0 vulkan --require-vulkan
check 0 cpu
check 4 cpu --require-vulkan
check 1 skip
check 2 vulkan --device-model '/sdcard/bad path.gguf'
echo "Device helper checks passed"
