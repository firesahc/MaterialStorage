# MediaStore 只读回归探针

独立测试 APK，Android 11 及以上。仅在隔离测试设备或独立用户中使用。每次新建都会在主外部卷 `Download/MCTest/` 下请求一个随机名称的文本文件。探针不接受用户输入的 URI、文件名或路径，不自动清理现场。保留输出，测试结束后仅清理本次记录的测试数据。

## 构建

在仓库根目录用 PowerShell 7 运行。需要 JDK 17 或 21、Android SDK Platform 35 和 Build Tools 36.0.0。SDK 默认从 `ANDROID_HOME` 或 `local.properties` 读取，可显式传入 `-Sdk`、`-BuildTools` 和 `-Api`。本地测试签名和构建产物位于已忽略的 `scripts/device/media-probe/build/` 中。

```powershell
pwsh -File scripts/device/media-probe/build.ps1
```

## 设备操作

下列命令会安装 APK 并实际写入测试文件。选定设备和测试用户，先关闭该测试包的只读规则和重定向，确认正常保存。所有命令都从仓库根目录执行。

```powershell
$serial = '<测试设备序列号>'
$userId = 10  # 改为当前测试用户 ID
$component = 'me.gm.cleaner.test.mediaprobe/.Probe'
adb -s $serial install --user $userId -r scripts/device/media-probe/build/probe.apk
foreach ($case in 'plain','pending','seed','overwrite','seed') {
    adb -s $serial shell am instrument --user $userId -w -r -e case $case $component
}
```

基线的五次操作都应返回 `result=completed`。第一次 `seed` 创建覆盖对照，第一次 `overwrite` 以 `wt` 模式替换其内容。最后一次 `seed` 创建新的原件并将其 URI 和随机文件名写入应用私有配置。随后给 `me.gm.cleaner.test.mediaprobe` 配置测试用户主外部卷的 `Download/MCTest/` 目录只读，确认策略已生效，保留原 APK 和应用数据。

```powershell
foreach ($case in 'plain','pending','overwrite') {
    adb -s $serial shell am instrument --user $userId -w -r -e case $case $component
}
```

## 判读证据

- `INSTRUMENTATION_STATUS: evidence=` 后为 JSON。记录调用 UID、请求名、URI、数据库行数、媒体字段和应用视角的 stat 结果。对照 `inserted`、`opened`、`closed` 和 `final`。pending 用例仅在关闭流后发布，失败保留现场。媒体库大小可能延迟更新，pending 实体路径也可能不同于请求路径。
- 普通和 pending 新建都应在 `stage=insert` 失败，最终 `rows=0` 且 `requestedErrno=2`。若返回 URI 后才拒绝打开，检查是否存在残留行或 `dataBytes=0`。用独立文件系统视角复核对应用户目录，包括隐藏文件；应用视角的不可见无法单独证明无残留。
- 覆盖前核验文件名、相对路径、所有者和原始内容。开启只读后应在 `stage=open` 拒绝，且 `final` 中 `seedUnchanged=true`。若原件已改变，关闭规则重新执行 `seed` 后再测。
- `observationError`、身份校验失败、缺少最终记录均需调查。仅有失败返回码不足以确认规则生效。需要测试叠加重定向时单独记录两侧目录和映射关系；若返回的相对路径变化，探针会停止写入。
