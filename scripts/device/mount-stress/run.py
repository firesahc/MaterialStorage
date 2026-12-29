"""隔离 Android ART 下的挂载事务压测。默认不构建，也不访问设备。"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
CPP = Path('app/src/main/cpp')
OUT = ROOT / 'build/mount-stress'
INVALID = [
    ('storage_root', 'invalid_source', 0, 22),
    ('trailing_slash', 'invalid_target', 0, 22),
    ('embedded_nul', 'invalid_source', 0, 22),
    ('null_target', 'invalid_target', 0, 22),
    ('too_long', 'invalid_source', 0, 36),
    ('unequal_lengths', 'invalid_args', -1, 22),
    ('second_target', 'invalid_target', 1, 22),
    ('null_sources', 'invalid_args', -1, 22),
    ('null_targets', 'invalid_args', -1, 22),
    ('null_source', 'invalid_source', 0, 22),
]


def check_invalid(row, index):
    case, stage, failed, error = INVALID[index]
    row['case'] = case
    expected = dict(plan='invalid', success=False, stage=stage, failedIndex=failed, errno=error,
                    phase=0, phaseName='prepare', namespaceDirty=False, forkCalls=0,
                    childExit=-1, childSignal=0, targetTerminated=False, targetDisposition='')
    row['mismatches'] = [key for key, value in expected.items() if row.get(key) != value]
    return not row['mismatches']


def run(*args, **options):
    return subprocess.run(list(map(str, args)), check=True, **options)


def git(*args):
    return run('git', *args, cwd=ROOT, stdout=subprocess.PIPE).stdout


def sdk_path():
    if os.getenv('ANDROID_HOME'):
        return Path(os.environ['ANDROID_HOME'])
    value = re.search(r'^sdk.dir=(.+)$', (ROOT / 'local.properties').read_text(), re.M)[1]
    return Path(value.replace('\\:', ':').replace('\\\\', '\\'))


def isolate(source):
    # 保留对子进程的真实监督和回收，只移除对事务目标的处置。
    call = r'(?m)^([ \t]*)terminate_target_if_same\([^;]*\);'
    result, count = re.subn(call, r'\1(void)0;', source)
    if count != 1 or result.count('terminate_target_if_same(') != 1:
        raise ValueError('目标处置入口已变化，需重新复核隔离边界')
    # shell UID 不能打开目标挂载命名空间。仅替换 switch_mnt_ns 的输入 FD。
    ns_open = r'(static bool switch_mnt_ns\(const char \*path\)\s*\{\s*int nsFd = TEMP_FAILURE_RETRY\(sys_open\()path,'
    result, count = re.subn(ns_open, r'\1"/dev/null",', result)
    if count != 1:
        raise ValueError('命名空间打开方式已变化，需重新复核隔离边界')
    if re.search(r'\b(?:sys_|__NR_|SYS_)(?:setns|mount|umount2)\b', result):
        raise ValueError('检测到绕过模拟层的挂载调用')
    call = 'int child_pid = sys_fork();'
    if result.count(call) != 1:
        raise ValueError('事务子进程入口已变化，需重新核对计数方式')
    return result.replace(call, '++forkCalls; ' + call)


def build(args):
    sdk = args.sdk or sdk_path()
    exe = '.exe' if os.name == 'nt' else ''
    host = 'windows-x86_64' if os.name == 'nt' else 'linux-x86_64'
    tools = sdk / 'ndk' / args.ndk / 'toolchains/llvm/prebuilt' / host / 'bin'
    platform = sdk / 'platforms/android-35/android.jar'
    d8 = sdk / 'build-tools/36.0.0' / ('d8.bat' if exe else 'd8')
    if not re.fullmatch('[a-fA-F0-9]{7,40}', args.baseline):
        raise ValueError('请指定本地基线提交哈希')
    commit = git('rev-parse', '--verify', args.baseline + '^{commit}').decode().strip()
    OUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=OUT) as tmp:
        work = Path(tmp)
        run('javac', '--release', '8', '-encoding', 'UTF-8', '-classpath', platform,
            '-d', work, HERE / 'MountStress.java')
        run(d8, '--lib', platform, '--min-api', '29', '--output', work / 'probe.jar', work / 'MountStress.class')
        archive = git('archive', '--format=zip', commit, '--', CPP / 'Mount.cpp', CPP / 'Mount.h', CPP / 'include')
        with zipfile.ZipFile(io.BytesIO(archive)) as files:
            files.extractall(work)
        for variant, base in [('baseline', work / CPP), ('current', ROOT / CPP)]:
            source = (base / 'Mount.cpp').read_text(encoding='utf-8')
            (work / 'ProbeMount.cpp').write_text(isolate(source), encoding='utf-8')
            lib = work / 'libstress.so'
            run(tools / ('clang++' + exe), '--target=aarch64-linux-android29', '-std=gnu++20',
                '-O2', '-fPIC', '-shared', '-static-libstdc++', '-Wl,--no-undefined',
                '-Wl,-z,max-page-size=16384', '-I', work, '-I', base, '-I', base / 'include',
                HERE / 'stress.cpp', '-llog', '-o', lib)
            symbols = run(tools / ('llvm-nm' + exe), '-Du', lib, stdout=subprocess.PIPE).stdout.decode()
            if re.search(r'\b(?:mount|setns|umount2|kill|pidfd_send_signal)\b', symbols):
                raise ValueError('被测库仍引用真实挂载或目标处置函数')
            dest = OUT / variant
            dest.mkdir(exist_ok=True)
            for name in ('probe.jar', 'libstress.so'):
                shutil.copyfile(work / name, dest / name)
            info = dict(variant=variant, source=commit if variant == 'baseline' else 'working-tree',
                        sha256=hashlib.sha256(lib.read_bytes()).hexdigest())
            (dest / 'build.json').write_text(json.dumps(info), encoding='utf-8')
            print(json.dumps(info), flush=True)


def execute(args):
    if not args.serial or not args.serial.strip():
        raise ValueError('执行需显式指定 --serial')
    local = OUT / args.variant
    info = json.loads((local / 'build.json').read_text(encoding='utf-8'))
    if hashlib.sha256((local / 'libstress.so').read_bytes()).hexdigest() != info['sha256']:
        raise ValueError('本地构建产物已变更，请重新构建')
    adb = ['adb', '-s', args.serial]
    remote = '/data/local/tmp/mc-mount-stress-' + secrets.token_hex(12)
    run(*adb, 'shell', f'[ "$(id -u)" = 2000 ] && mkdir -m 700 {remote}', timeout=15)
    try:
        run(*adb, 'push', local / 'probe.jar', local / 'libstress.so', remote + '/',
            stdout=sys.stderr, timeout=30)
        cmd = (f'cd {remote} && chmod 400 probe.jar libstress.so && '
               f'CLASSPATH={remote}/probe.jar timeout {args.seconds} /system/bin/app_process64 '
               f'/system/bin MountStress {remote}/libstress.so {args.iterations} {args.pressure} {args.plan}')
        result = subprocess.run(adb + ['shell', '-T', cmd], stdout=subprocess.PIPE, timeout=args.seconds + 15)
        count = 0
        passed = True
        for line in result.stdout.decode().splitlines():
            row = json.loads(line)
            if row['iteration'] != count or row['uid'] != 2000:
                raise ValueError('非预期进程或样本序号')
            passed &= check_invalid(row, count) if args.plan == 'invalid' else row['success'] is True
            print(json.dumps(dict(row, build=info)), flush=True)
            count += 1
        result.check_returncode()
        return 0 if passed and count == args.iterations else 1
    finally:
        run(*adb, 'shell', f'rm -f {remote}/probe.jar {remote}/libstress.so && rmdir {remote}', timeout=15)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--baseline', default='efd19894')
    parser.add_argument('--sdk', type=Path)
    parser.add_argument('--ndk', default='27.0.12077973')
    parser.add_argument('--build', action='store_true')
    parser.add_argument('--serial')
    parser.add_argument('--execute', action='store_true')
    parser.add_argument('--variant', choices=('baseline', 'current'), default='current')
    parser.add_argument('--iterations', type=int, default=40)
    parser.add_argument('--seconds', type=int, default=90)
    parser.add_argument('--pressure', choices=('none', 'gc', 'fd', 'both'), default='both')
    parser.add_argument('--plan', choices=('empty', 'rules', 'both', 'invalid'), default='both')
    args = parser.parse_args()
    if args.plan == 'invalid':
        if args.variant != 'current':
            parser.error('invalid 仅用于 current')
        args.iterations, args.pressure = len(INVALID), 'none'
    if not 1 <= args.iterations <= 2000 or not 35 <= args.seconds <= 600:
        parser.error('iterations 需为 1～2000，seconds 需为 35～600')
    if args.build:
        build(args)
    if args.execute:
        return execute(args)
    if not args.build:
        print(json.dumps(vars(args), default=str))
    return 0


if __name__ == '__main__':
    sys.exit(main())
