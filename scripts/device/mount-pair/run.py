"""双进程私有挂载命名空间验证。默认不构建、不访问设备。"""
import argparse
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]


def build(sdk, dest):
    if not sdk:
        value = re.search(r'^sdk.dir=(.+)$', (ROOT / 'local.properties').read_text(encoding='utf-8'), re.M)[1]
        sdk = value.replace('\\:', ':').replace('\\\\', '\\')
    ndk = Path(sdk) / 'ndk/27.0.12077973/toolchains/llvm/prebuilt'
    compiler = ndk / ('windows-x86_64/bin/clang++.exe' if os.name == 'nt' else 'linux-x86_64/bin/clang++')
    cpp = ROOT / 'app/src/main/cpp'
    tests = ROOT / 'app/src/test/cpp'
    fixture = (tests / 'mount_namespace_test.cpp').read_text(encoding='utf-8')
    helpers, sep, _ = fixture.partition('\nint main() {')
    if not sep or 'Mount::execute_mount_child(' not in helpers:
        raise ValueError('单进程夹具入口发生变化，需复核共享部分')
    dest.with_name('fixture.inc').write_text(helpers, encoding='utf-8')
    subprocess.run([compiler, '--target=aarch64-linux-android26', '-std=gnu++20', '-O2',
                    '-ffunction-sections', '-fdata-sections', '-static-libstdc++',
                    '-Wl,--gc-sections', '-Wl,-z,max-page-size=16384',
                    '-I', cpp / 'include', '-I', cpp, '-I', tests, '-I', dest.parent,
                    HERE / 'pair.cpp', '-llog', '-o', dest], check=True)


def execute(serial, binary):
    adb = ['adb', '-s', serial]
    remote = '/data/local/tmp/mc-pair-' + secrets.token_hex(12)
    subprocess.run(adb + ['shell', f'[ "$(id -u)" = 2000 ] && mkdir -m 700 {remote}'],
                   check=True, timeout=15)
    try:
        subprocess.run(adb + ['push', binary, remote + '/pair'], check=True, timeout=30)
        cmd = f'chmod 500 {remote}/pair && su -c {remote}/pair'
        out = subprocess.run(adb + ['shell', '-T', cmd], timeout=480, stdout=subprocess.PIPE)
        print(out.stdout.decode(), end='')
        out.check_returncode()
        if b'PASS mount pair' not in out.stdout.splitlines():
            raise RuntimeError('缺少完整双进程回执')
    finally:
        subprocess.run(adb + ['shell', f'rm -f {remote}/pair && rmdir {remote}'],
                       check=True, timeout=15)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', default=os.getenv('ANDROID_HOME'))
    parser.add_argument('--build', action='store_true')
    parser.add_argument('--execute', action='store_true')
    parser.add_argument('--serial')
    args = parser.parse_args()
    if args.execute and not (args.serial and args.serial.strip()):
        parser.error('执行需显式指定 --serial')
    if args.build or args.execute:
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / 'pair'
            build(args.sdk, binary)
            print('BUILD OK', flush=True)
            if args.execute:
                execute(args.serial, binary)
    else:
        parser.print_help()
