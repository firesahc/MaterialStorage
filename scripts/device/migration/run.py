"""在独占的 ADB shell 临时目录运行 Debug APK 中的迁移代码。"""
import argparse
import hashlib
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
DEBUG = ROOT / 'app/build/outputs/apk/debug'
COMMON = ROOT / 'core/common/build/intermediates/compile_library_classes_jar/debug/classes.jar'


def sdk_path():
    if os.getenv('ANDROID_HOME'):
        return Path(os.environ['ANDROID_HOME'])
    properties = (ROOT / 'local.properties').read_text(encoding='utf-8')
    value = re.search(r'^sdk.dir=(.+)$', properties, re.M)[1]
    return Path(value.replace('\\:', ':').replace('\\\\', '\\'))


def run(*args, **options):
    return subprocess.run(list(map(str, args)), check=True, timeout=90, **options)


def build(work, sdk):
    platform = sdk / 'platforms/android-35/android.jar'
    d8 = sdk / 'build-tools/36.0.0' / ('d8.bat' if os.name == 'nt' else 'd8')
    run('javac', '--release', '8', '-Xlint:-options', '-encoding', 'UTF-8', '-classpath',
        os.pathsep.join(map(str, (platform, COMMON))), '-d', work, HERE / 'MigrationProbe.java')
    run(d8, '--lib', platform, '--classpath', COMMON, '--min-api', '26',
        '--output', work / 'probe.jar', *work.glob('*.class'))


def execute(work, serial, volume=False):
    adb = ['adb', '-s', serial]
    remote = '/data/local/tmp/mc-migration-' + secrets.token_hex(12)
    print('工作目录', remote, flush=True)
    run(*adb, 'shell', f'[ "$(id -u)" = 2000 ] && mkdir -m 700 {remote}')
    try:
        run(*adb, 'push', work / 'probe.jar', work / 'app.apk', remote + '/')
        cmd = (f'cd {remote} && chmod 400 probe.jar app.apk && '
               f'CLASSPATH={remote}/probe.jar:{remote}/app.apk timeout 60 '
               f'/system/bin/app_process /system/bin MigrationProbe {remote}')
        if volume:
            cmd += " volume"
        result = subprocess.run([*adb, 'shell', '-T', cmd], stdout=subprocess.PIPE,
                                encoding='utf-8', timeout=90)
        print(result.stdout, end='')
        result.check_returncode()
        if 'MIGRATION_OK' not in result.stdout.splitlines():
            raise RuntimeError('未收到迁移验证完成标记')
    finally:
        run(*adb, 'shell', f'rm -f {remote}/probe.jar {remote}/app.apk && rmdir {remote}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path)
    parser.add_argument('--serial')
    parser.add_argument('--volume', action='store_true', help='同时在用户 0 的 Download 中创建独占临时目录')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--build', action='store_true', help='只检查探针编译，不访问设备')
    mode.add_argument('--execute', action='store_true', help='允许在指定设备的独占临时目录读写')
    args = parser.parse_args()
    if not args.execute and not args.build:
        print('预演，不构建也不访问设备。执行需 --execute --serial <设备序列号>')
        return
    if args.execute and not (args.serial and args.serial.strip()):
        parser.error('执行需指定 --serial')
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        build(work, args.sdk or sdk_path())
        if args.execute:
            apk, = DEBUG.glob('*.apk')
            local = work / 'app.apk'
            shutil.copyfile(apk, local)
            print('APK SHA-256', hashlib.sha256(local.read_bytes()).hexdigest(), flush=True)
            execute(work, args.serial, args.volume)


if __name__ == '__main__':
    main()
