"""在最终 APK 中检查外部加载契约，不能用 DEX 字符串命中代替实际定义。"""
import io
import re
import struct
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LOADER = 'me.gm.cleaner.runtime.server.CleanerServerLoader'
HOOK = 'me.gm.cleaner.runtime.mediaprovider.hook.XposedInit'
FILE_UTILS = 'me.gm.cleaner.core.common.RuntimeFileUtils'
INLINE = 'me.gm.cleaner.runtime.mediaprovider.hook.InlineHookConfig'
PUBLIC, STATIC, NATIVE = 1, 8, 256


def require(condition, message):
    if not condition:
        raise ValueError(message)


class Dex:
    def __init__(self, data):
        self.data = data
        require(data.startswith(b'dex\n'), '非法 DEX')
        self.strings = self.u32(60)
        self.types = self.u32(68)
        self.protos = self.u32(76)

    def u32(self, pos):
        return struct.unpack_from('<I', self.data, pos)[0]

    def leb(self, pos):
        result = 0
        for shift in range(0, 35, 7):
            byte = self.data[pos]
            pos += 1
            result |= (byte & 127) << shift
            if byte < 128:
                return result, pos
        raise ValueError('非法 ULEB128')

    def string(self, index):
        _, start = self.leb(self.u32(self.strings + index * 4))
        return self.data[start:self.data.index(0, start)].decode('ascii', 'replace')

    def descriptor(self, index):
        return self.string(self.u32(self.types + index * 4))

    def prototype(self, index):
        result, args = struct.unpack_from('<II', self.data, self.protos + 12 * index + 4)
        types = struct.unpack_from(f'<{self.u32(args)}H', self.data, args + 4) if args else ()
        return '(' + ''.join(map(self.descriptor, types)) + ')' + self.descriptor(result)

    def members(self, pos):
        sizes = []
        for _ in range(4):
            count, pos = self.leb(pos)
            sizes.append(count)
        # 静态字段、实例字段、直接方法、虚方法分别使用独立的差分索引。
        for group, count in enumerate(sizes):
            index = 0
            for _ in range(count):
                delta, pos = self.leb(pos)
                flags, pos = self.leb(pos)
                index += delta
                offset = self.u32(84 if group < 2 else 92) + 8 * index
                kind, name = struct.unpack_from('<HI', self.data, offset + 2)
                if group >= 2:
                    _, pos = self.leb(pos)
                    yield self.string(name) + self.prototype(kind), flags
                else:
                    if self.string(name) == 'CREATOR' and self.descriptor(kind) in (
                        'Landroid/os/Parcelable$Creator;', 'Landroid/os/Parcelable$ClassLoaderCreator;',
                    ):
                        yield 'CREATOR', flags

    def definitions(self, wanted):
        for i in range(self.u32(96)):
            offset = self.u32(100) + 32 * i
            name = self.descriptor(self.u32(offset))[1:-1].replace('/', '.')
            if name in wanted and self.u32(offset + 4) & PUBLIC:
                pos = self.u32(offset + 24)
                yield name, dict(self.members(pos)) if pos else {}


def check_dex(archive, contracts, label):
    found = {}
    for name in archive.namelist():
        if re.fullmatch(r'classes\d*\.dex', name):
            found.update(Dex(archive.read(name)).definitions(contracts))
    for cls, members in contracts.items():
        require(cls in found, f'{label} 缺少类 {cls}')
        for member, flags in members.items():
            actual = found[cls].get(member)
            require(actual is not None and actual & flags == flags,
                    f'{label} 缺少成员或访问标志错误 {cls}.{member}')


def verify(path):
    model = ROOT / 'core/ipc-contract/src/main/aidl/me/gm/cleaner/model'
    parcelables = {'me.gm.cleaner.model.' + f.stem: {'CREATOR': PUBLIC | STATIC}
                   for f in model.glob('*.aidl')}
    require(parcelables, '没有找到 Parcelable 契约')
    hook = {'<init>()V': PUBLIC,
            'handleLoadPackage(Lde/robv/android/xposed/callbacks/XC_LoadPackage$LoadPackageParam;)V': PUBLIC}
    inline = {'a([Ljava/lang/String;ZZ)V': NATIVE, 'init()Ljava/lang/String;': NATIVE}
    storage = {sig: NATIVE for sig in (
        'c([B[B[BZ)I', 'b(Ljava/lang/String;)I', 'a([Ljava/lang/String;I)Z', 'a(Ljava/lang/String;IZ)V',
        'b(IZ)[J', 'b(I)I', 'a(I[Ljava/lang/String;)[I',
        'a(IIZZ[Ljava/lang/String;[Ljava/lang/String;)Z',
        'c(IIJZZ[Ljava/lang/String;[Ljava/lang/String;)Ljava/lang/String;')}
    loader = {method + '([Ljava/lang/String;)V': PUBLIC | STATIC for method in ('main', 'entry')}
    with zipfile.ZipFile(path) as apk:
        require(apk.read('assets/xposed_init').decode().strip() == HOOK, 'Xposed 入口名称不匹配')
        for abi in ('arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64'):
            for lib in ('starter', 'storage', 'inline'):
                data = apk.read(f'lib/{abi}/lib{lib}.so')
                require(data.startswith(b'\x7fELF'), f'{abi} {lib} 不是 ELF')
                if lib == 'starter':
                    require(LOADER.encode() in data, f'{abi} 启动类名不匹配')
        shared = {HOOK: hook, INLINE: inline, FILE_UTILS: storage, **parcelables}
        check_dex(apk, {LOADER: loader, **shared}, 'APK')
        with zipfile.ZipFile(io.BytesIO(apk.read('assets/main.jar'))) as jar:
            check_dex(jar, shared, 'main.jar')
    print(f'APK 入口、JNI、{len(parcelables)} 个 Parcelable、4 个 ABI 和 main.jar 检查通过')


if __name__ == '__main__':
    verify(sys.argv[1])
