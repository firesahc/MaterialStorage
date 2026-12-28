"""arm64 设备短窗口采集。先启动专用探针，传其主进程 PID，默认仅显示计划。

python capture.py --serial SERIAL --pid 1234 --out A.trace --seconds 6 --execute
python analyze.py A.trace --out A.csv
"""
import argparse
import json
import secrets
import subprocess
from pathlib import Path


# 只配置本次创建的实例。设备端负责定时停止和清理，即使主机中途断开。
SCRIPT = r"""
set -eu
[ "$(id -u)" = 0 ] && [ "$(uname -m)" = aarch64 ] || exit 10
if [ "$media" = 0 ]; then media=$(pidof com.android.providers.media.module); fi
case "$media" in ''|*[!0-9]*) exit 11;; esac
[ "$media" != "$app" ] || exit 12
start() { sed 's/^.*) //' "/proc/$1/stat" | cut -d' ' -f20; }
tasks() { ls "/proc/$1/task" | tr '\n' ' '; }
fds() { ls -l "/proc/$media/fd" | awk '$NF=="/dev/fuse" {print $(NF-2)}' | sort -n | tr '\n' ' '; }
a=$(start "$app")
m=$(start "$media")
f=$(fds)
[ -n "$a" ] && [ -n "$m" ] && [ -n "$f" ] || exit 13
cd /sys/kernel/tracing/instances || exit 14
mkdir "$instance"
cleanup() {
    cd /sys/kernel/tracing/instances
    echo 0 > "$instance/tracing_on"
    echo 0 > "$instance/events/enable"
    rmdir "$instance"
}
trap cleanup EXIT
trap 'exit 15' HUP INT TERM
cd "$instance"
echo 0 > tracing_on
echo 4096 > buffer_size_kb
echo mono > trace_clock
echo 1 > options/event-fork
app_ids=$(tasks "$app")
media_ids=$(tasks "$media")
[ -n "$app_ids" ] && [ -n "$media_ids" ] || exit 16
echo "$app_ids $media_ids" > set_event_pid
for ev in sys_enter sys_exit; do
    echo 'id == 63 || id == 66 || id == 79' > "events/raw_syscalls/$ev/filter"
    echo 1 > "events/raw_syscalls/$ev/enable"
done
echo 1 > tracing_on
sleep "$seconds"
echo 0 > tracing_on
[ "$a" = "$(start "$app")" ] && [ "$m" = "$(start "$media")" ] && [ "$f" = "$(fds)" ] || exit 17
echo "$app_ids $(tasks "$app")"
echo "$f"
cat trace
"""


def capture(args):
    script = (f"app={args.pid}\nmedia={args.media_pid}\nseconds={args.seconds}\n"
              f"instance=mc_fuse_{secrets.token_hex(8)}\n" + SCRIPT)
    result = subprocess.run(
        ["adb", "-s", args.serial, "shell", "-T", "su", "-c", "sh"],
        input=script.encode(), stdout=subprocess.PIPE, timeout=args.seconds + 60, check=True)
    app, fds, trace = result.stdout.split(b"\n", 2)
    meta = {"app": sorted(set(map(int, app.split()))), "fds": list(map(int, fds.split()))}
    if args.pid not in meta["app"] or not meta["fds"] or not trace.startswith(b"# tracer:"):
        raise ValueError("无效的探针或 FUSE 采集元数据")
    with args.out.open("xb") as dest:
        dest.write(("# mc-fuse " + json.dumps(meta) + "\n").encode())
        dest.write(trace)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--pid", required=True, type=int, help="探针主进程 PID")
    parser.add_argument("--media-pid", type=int, default=0, help="默认查找 com.android.providers.media.module")
    parser.add_argument("--seconds", type=int, choices=range(1, 31), default=6)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--execute", action="store_true", help="实际执行 Root 短窗口跟踪")
    args = parser.parse_args()
    if args.pid <= 0 or args.media_pid < 0 or not args.serial.strip() or args.out.exists():
        parser.error("设备、PID 无效或目标文件已存在")
    if not args.execute:
        print(f"仅预览：设备 {args.serial}，探针 {args.pid}，{args.seconds} 秒，输出 {args.out}")
        return
    try:
        capture(args)
    except (OSError, ValueError, subprocess.SubprocessError) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
