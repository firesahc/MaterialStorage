"""只读核对同一 Android 用户下存活进程的简单目录映射，默认仅预览。"""
import argparse
import json
import re
import shlex
import stat
import subprocess
import sys


SCRIPT = r'''
set -eu
[ "$(id -u)" = 0 ] || exit 10
uid=$(cmd package list packages -U --user "$user" "$package" |
    awk -v pkg="package:$package" '$1==pkg && $2~/^uid:[0-9]+$/ {print substr($2,5)}')
[ -n "$uid" ] && [ "$((uid / 100000))" = "$user" ] || exit 11
identity() {
    local name p found actual start ns
    for name in "$@"; do
        found=''
        for p in $(pidof "$name"); do
            actual=$(awk '/^Uid:/ {print $2}' "/proc/$p/status") || return 12
            [ "$actual" = "$uid" ] || continue
            [ -z "$found" ] || return 13
            found=$p
        done
        [ -n "$found" ] || return 14
        start=$(sed 's/^.*) //' "/proc/$found/stat" | cut -d' ' -f20)
        ns=$(readlink "/proc/$found/ns/mnt") || return 15
        echo "$name $found $uid $start $ns"
    done
}
dirs() {
    stat -Lc '%d %i %u %g %a %f' "$1/$source" "$1/$target"
}
before=$(identity "$@") || exit 16
echo "$before"
dirs "/data/media/$user"
for name in "$@"; do
    p=$(echo "$before" | awk -v key="$name" '$1==key {print $2}')
    dirs "/proc/$p/root/storage/emulated/$user"
done
dirs "/data/media/$user"
after=$(identity "$@") || exit 17
echo "$after"
'''


def directory(line):
    dev, inode, uid, gid, mode, flags = line.split()
    if not stat.S_ISDIR(int(flags, 16)) or int(inode) <= 0:
        raise ValueError('路径不是可确认的目录')
    return dict(device=int(dev), inode=int(inode), uid=int(uid), gid=int(gid), mode=mode)


def parse(text, user, names):
    lines = text.splitlines()
    n = len(names)
    if len(lines) != 4 * n + 4 or lines[:n] != lines[-n:]:
        raise ValueError('采样不完整或进程身份变化')
    if lines[n:n+2] != lines[-n-2:-n]:
        raise ValueError('采样期间底层目录变化')
    physical = dict(source=directory(lines[n]), target=directory(lines[n+1]))
    processes = []
    for i, expected in enumerate(names):
        name, pid, uid, start, namespace = lines[i].split()
        if (name != expected or int(uid) // 100000 != user or int(pid) <= 0 or
                int(start) <= 0 or not re.fullmatch(r'mnt:\[\d+\]', namespace)):
            raise ValueError('进程身份异常')
        index = n + 2 + 2 * i
        source, target = map(directory, lines[index:index+2])
        matched = (source['device'], source['inode']) == (target['device'], target['inode'])
        processes.append(dict(name=name, pid=int(pid), uid=int(uid), startTicks=int(start),
                              namespace=namespace, source=source, target=target, matched=matched))
    if len({p['pid'] for p in processes}) != n or len({p['uid'] for p in processes}) != 1:
        raise ValueError('进程重复或 UID 不一致')
    return dict(physical=physical, processes=processes, matched=all(p['matched'] for p in processes))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--user', type=int, required=True)
    parser.add_argument('--package', required=True)
    parser.add_argument('--process', action='append', required=True)
    parser.add_argument('--source', required=True, help='用户主存储下的来源相对路径')
    parser.add_argument('--target', required=True, help='用户主存储下的目标相对路径')
    parser.add_argument('--execute', action='store_true')
    args = parser.parse_args(argv)
    if not args.serial.strip() or args.user < 0 or not re.fullmatch(r'[\w.]+', args.package, re.ASCII):
        parser.error('设备、用户或包名无效')
    if (len(set(args.process)) != len(args.process) or
            any(not re.fullmatch(re.escape(args.package) + r'(?::[\w.]+)?', p) for p in args.process)):
        parser.error('进程名需唯一，且为包名或包名加私有进程后缀')
    for path in [args.source, args.target]:
        if any(part in ('', '.', '..') for part in path.split('/')) or not path.isprintable():
            parser.error('请传入规范的相对目录')
    if args.source == args.target:
        parser.error('来源与目标不能相同')
    report = vars(args).copy()
    if not args.execute:
        print(json.dumps(report))
        return 0
    script = ''.join(f'{key}={shlex.quote(str(report[key]))}\n'
                     for key in ('user', 'package', 'source', 'target'))
    script += 'set -- ' + shlex.join(args.process) + '\n' + SCRIPT
    try:
        result = subprocess.run(['adb', '-s', args.serial, 'shell', '-T', 'su', '-c', 'sh'],
                                input=script.encode(), stdout=subprocess.PIPE, check=True, timeout=20)
        report.update(parse(result.stdout.decode(), args.user, args.process))
        code = 0 if report['matched'] else 1
    except (ValueError, OSError, subprocess.SubprocessError) as exc:
        report.update(matched=None, error=str(exc))
        code = 2
    print(json.dumps(report, sort_keys=True))
    return code


if __name__ == '__main__':
    sys.exit(main())
