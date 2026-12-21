#!/usr/bin/env bash
# Host-only inference comparison. Does not install anything on Android.
set -euo pipefail
probe=$(realpath "${1:?Pass built probe executable}")
model=$(realpath "${2:?Pass Qwen3-8B-Q4_K_M.gguf}")
test -x "$probe" && test -r "$model"
test "$(stat -c %s "$model")" = 5027784512
printf '%s  %s\n' 120307ba529eb2439d6c430d94104dabd578497bc7bfe7e322b5d9933b449bd4 "$model" | sha256sum -c
for budget in 1024 0; do
  python3 -c 'import os,sys; f=os.open(sys.argv[1],os.O_RDONLY); os.posix_fadvise(f,0,0,os.POSIX_FADV_DONTNEED); os.close(f)' "$model"
  (
    if test "$budget" = 1024; then ulimit -d 2097152; fi
    timeout 180 env -i PATH=/usr/bin:/bin HOME=/tmp GGML_CPU_DISABLE_FUSION=1 LLAMA_DISK_STREAM_MB="$budget" "$probe" "$model"
  ) >"arena-$budget.log" 2>&1 || { tail -35 "arena-$budget.log" >&2; exit 1; }
  grep -E '^(LOAD|PREFILL|DECODE|DONE)' "arena-$budget.log"
done
test "$(grep -c '^TOKEN ' arena-1024.log)" = 8
diff -u <(grep '^TOKEN ' arena-0.log) <(grep '^TOKEN ' arena-1024.log)
grep -E '^DONE .*arena_bytes=1073741824 .*direct_io=1' arena-1024.log
awk '/^DONE / {split($2,a,"="); if (a[2]+0 > 2097152) exit 1; seen=1} END {if(!seen) exit 1}' arena-1024.log
