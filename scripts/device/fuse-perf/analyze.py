"""离线分析本目录探针的 arm64 ftrace。时间相关不代表按 FUSE unique 配对。

python analyze.py A.trace --out A.csv
python analyze.py traceA.trace --pid 28630 --out legacy.csv  # 旧版已过滤的 trace
"""
import argparse
import csv
import json
import re
from collections import Counter
from pathlib import Path

READ, WRITEV, STAT = 63, 66, 79
COLUMNS = "total dispatch pre lstat post writev tail pkg cache dir leaf".split()
EVENT = re.compile(
    r"-(\d+)\s+\[\d+\]\s+\S+\s+(\d+)\.(\d{6}): "
    r"sys_(enter|exit): NR (-?\d+) (?:\(([0-9a-f]+),.*\)|= (-?\d+))$"
)


def parse(lines):
    events, meta, expected = [], {}, None
    probes = set()
    seen = 0
    for line in lines:
        line = line.strip()
        if line.startswith("# mc-fuse "):
            meta = json.loads(line[10:])
        elif line.startswith("# entries-in-buffer/entries-written:"):
            saved, written = line.split()[2].split("/")
            if int(saved) != int(written):
                raise ValueError("ftrace 环形缓冲发生覆盖")
            expected = int(saved)
        elif "LOST " in line:
            raise ValueError("ftrace 丢失事件")
        elif line and not line.startswith("#"):
            seen += 1
            if "sys_enter:" not in line and "sys_exit:" not in line:
                continue
            m = EVENT.search(line)
            if not m:
                raise ValueError("无法识别的 raw_syscalls 格式")
            tid, sec, usec, phase, nr, arg, ret = m.groups()
            # 从探针线程名核对单线程采样。
            if meta and re.fullmatch(r"mc-fuse-\d+", line[:m.start()]) and nr == "79":
                probes.add(int(tid))
            if int(nr) in (STAT, READ, WRITEV):
                events.append((int(sec + usec), int(tid), int(nr), phase == "enter",
                               int(arg, 16) if arg else int(ret)))
    if expected is None or seen != expected:
        raise ValueError(f"缺少 ftrace 头或截断，预期 {expected} 行，实际 {seen}")
    if len(probes) > 1:
        raise ValueError("多工作线程负载不能按串行探针时序分段")
    if "filtered" in meta:
        if not probes or not probes.issubset(set(meta["app"]) & set(meta["filtered"])):
            raise ValueError("未覆盖 mc-fuse 探针线程，请先启动延时负载再采集")
        # 结束时新增的忙线程也可能处理过 FUSE 请求，无法用 syscall 快照排除。
        uncovered = (set(meta["workers"]) | set(meta["workers_end"]) |
                     set(meta["media_end"])) - set(meta["filtered"])
        if uncovered:
            raise ValueError(f"MediaProvider 有未覆盖线程 {sorted(uncovered)}，请预热后重采")
    if probes:
        meta["app"].extend(probes)
        meta["probe"] = probes.pop()
    return meta, events


def segment(start, end, rows):
    # 对每层只接受同线程 read 返回、lstat 出入、writev 出入，拒绝混入其他请求。
    # 上次 writev 可在应用已开始下次 stat 后才退出，不能计入本轮。
    active = set()
    filtered = []
    for event in rows:
        _, tid, nr, enter, _ = event
        if nr == READ:
            active.add(tid)
        if tid in active:
            filtered.append(event)
    rows = filtered
    if len(rows) != 20:
        return None
    last = start
    sums = [0] * 5
    levels = []
    for i, lengths in enumerate(((64,), (46,), (48,), range(45, 49))):
        group = rows[i * 5:i * 5 + 5]
        if [(nr, enter) for _, _, nr, enter, _ in group] != [
            (READ, False), (STAT, True), (STAT, False), (WRITEV, True), (WRITEV, False)
        ]:
            return None
        if (len({e[1] for e in group}) != 1 or group[0][4] not in lengths
                or group[2][4] != 0 or group[4][4] != 144):
            return None
        for j, (ts, *_) in enumerate(group):
            if ts < last:
                return None
            sums[j] += ts - last
            last = ts
        levels.append(last - group[0][0])
    if last <= end:
        return [end - start, *sums, end - last, *levels]
    return None


def analyze(lines, pid=None):
    meta, events = parse(lines)
    app = set(meta.get("app", []))
    if "probe" in meta:
        if pid is not None and pid != meta["probe"]:
            raise ValueError("指定 TID 和 mc-fuse 工作线程不一致")
        pid = meta["probe"]
    if pid is None:
        counts = Counter(t for _, t, n, enter, _ in events if t in app and n == STAT and enter)
        if not counts or (len(counts) > 1 and counts.most_common(2)[1][1] * 2 >= max(counts.values())):
            raise ValueError("无法确定串行探针工作线程，请指定 --pid TID")
        pid = counts.most_common(1)[0][0]
    if app and pid not in app:
        raise ValueError("指定线程不属于已采集的探针")
    # 旧版采集只跟踪探针和 FUSE 工作线程；新版用 /dev/fuse FD 识别动态线程。
    fds = set(meta.get("fds", []))
    workers = {t for _, t, n, enter, fd in events if t != pid and t not in app
               and enter and n in (READ, WRITEV) and (not fds or fd in fds)}
    workers.update(meta.get("workers", []))
    workers.update(meta.get("workers_end", []))
    if not workers:
        raise ValueError("没有可验证的工作线程，不能将缺失采集解释为无请求")
    start, rows, totals, samples = None, [], [], []
    no_read = four_reads = failed = 0
    for ts, tid, nr, enter, value in events:
        if tid == pid and nr == STAT:
            if enter:
                if start is not None:
                    raise ValueError("探针 stat 重叠或缺少退出事件")
                start, rows = ts, []
            elif start is not None:
                if ts < start:
                    raise ValueError("探针时间戳逆序")
                if value:
                    failed += 1
                else:
                    totals.append(ts - start)
                    reads = [e[4] for e in rows if e[2] == READ]
                    no_read += not reads
                    four_reads += len(reads) == 4 and reads[:3] == [64, 46, 48] and 45 <= reads[3] <= 48
                    sample = segment(start, ts, rows) if all(
                        not fds or n != WRITEV or not en or arg in fds
                        for _, _, n, en, arg in rows) else None
                    if sample:
                        samples.append(sample)
                start = None
        elif start is not None and tid in workers and not (nr == READ and enter):
            rows.append((ts, tid, nr, enter, value))
    if not totals:
        raise ValueError("没有完整且成功的探针 stat")
    summary = dict(tid=pid, workers=sorted(workers), complete=len(totals), failed=failed,
                   no_read=no_read, four_reads=four_reads, strict=len(samples),
                   total_us=quantiles(totals),
                   strict_us={k: quantiles(col) for k, col in zip(COLUMNS, zip(*samples))})
    if "filtered" in meta:
        summary["processes"] = {k: meta[k] for k in ("pid", "start", "media_pid", "media_start")}
    return summary, samples


def quantiles(values):
    values = sorted(values)
    return {f"p{p}": values[len(values) * p // 100] for p in (50, 95, 99)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trace", type=Path)
    parser.add_argument("--pid", type=int, help="探针工作线程 TID，旧 trace 必填")
    parser.add_argument("--out", type=Path, required=True, help="严格样本 CSV，单位微秒")
    args = parser.parse_args()
    try:
        with args.trace.open(encoding="utf-8-sig", errors="replace") as f:
            summary, samples = analyze(f, args.pid)
        with args.out.open("x", newline="", encoding="utf-8") as f:
            writer = csv.writer(f)
            writer.writerow(COLUMNS)
            writer.writerows(samples)
        print(json.dumps(summary, indent=2))
    except (OSError, ValueError) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
