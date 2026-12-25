# 挂载与保留目录实机验证

测试包 `me.gm.cleaner.test` 在自己的 Android 进程中使用文件 API 读写。脚本仅负责启动 instrumentation 和检查返回的身份、阶段、随机标识与结果。每个阶段都会重新启动测试应用，因此只证明当次应用视图，不证明原进程热更新。默认离线演练不会调用 adb。

## 准备隔离环境

仅使用 Android 11+ 隔离测试设备或单独测试用户。先确认测试包名未被占用、主外部卷为 `/storage/emulated/<用户 ID>`、`MCTest` 未存放其他数据，且没有指向日常目录的规则。脚本不安装应用、不授予权限、不修改规则、不清理文件。不要在日常用户上运行。

在仓库根目录使用 PowerShell 7、JDK 17 或 21、Android SDK Platform 35 和 Build Tools 36.0.0。前两条命令只做本地验证与 APK 构建，最后一条命令实际安装应用。安装失败时先核对包名和用户，勿覆盖已有包。

```powershell
pwsh -File scripts/device/mount-probe/test.ps1
pwsh -File scripts/device/media-probe/build.ps1 -Probe mount-probe
$serial = '<隔离设备序列号>'
$userId = 10  # 替换成测试用户 ID
adb -s $serial install --user $userId scripts/device/mount-probe/build/probe.apk
```

切换至该测试用户，在系统特殊应用权限中为 Mount Probe 开启所有文件访问权限，以测试公共目录。测试完成后撤销。保持该用户解锁，关闭测试包的只读与重定向规则，等待策略生效。

## 分段验证

1. 建立基线。Seed 在 `MCTest` 下创建缺少的测试目录，在 `Visible`、`Backing`、`Visible/Keep`、`Backing/Keep` 各独占新建一个同名、不同内容的 `mc-<RunId>.txt` 并读回。保存输出的 32 位 RunId，失败后勿继续。

```powershell
$check = './scripts/device/mount-check.ps1'
$device = @{ Serial = $serial; UserId = $userId; DryRun = $false }
& $check @device -Mode Seed -AllowWrite
$id = '<本次 Seed 输出的 RunId>'
```

2. 仅为该用户的测试包按表中顺序启用两条规则。路径相对于 `/storage/emulated/<用户 ID>/MCTest/`，实际填写完整绝对路径。等待策略生效后执行 Verify。它不写测试数据，要求应用从 Visible 读到 Backing 标记，从 Visible/Keep 读到原保留标记，同时检查 Backing 及其 Keep 对照。

| 顺序 | 类型 | source（实际目录） | target（应用可见目录） |
| --- | --- | --- | --- |
| 1 | MAP | Backing | Visible |
| 2 | PRESERVE | Visible/Keep | Visible/Keep |

```powershell
& $check @device -Mode Verify -RunId $id
```

3. 可选写入验证。保持规则生效。Write 会先重复读验证，再分别在 Visible 和 Visible/Keep 独占新建 `mc-write-<RunId>.txt`，校验映射写入可通过 Backing 读回，保留写入未落入 Backing/Keep。每个 RunId 仅执行一次 Write。

```powershell
& $check @device -Mode Write -RunId $id -AllowWrite
```

4. 关闭上述两条规则，等待策略生效。只有执行了 Write 才运行 Audit。它要求四处基线标记恢复原值，写入文件只存在于 Backing 和 Visible/Keep。读权限错误、文件缺失、错误落点均会失败。

```powershell
& $check @device -Mode Audit -RunId $id
```

每阶段的原始回执位于 `artifacts/device/<设备>/<时间>-mount-<阶段>-<RunId>/mount-check.txt`。阶段失败时检查失败步骤、权限、服务状态及当前规则，保留现场。完成后仅清理本次随机标识对应的测试文件并撤销测试规则和授权。离线测试覆盖响应解析与本地目录正反例，不能替代设备上的映射和保留写入验证。
