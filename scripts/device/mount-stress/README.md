# 隔离挂载事务的 ART 压力对照

夹具用于区分真实挂载等待和 `fork` 后运行库问题。两版均用普通 ADB shell 的 `app_process64` 运行同一份 Java 入口。JNI 调用被测 `Mount::bind_mount_status`，目标固定为当前夹具进程。保留真实进程身份核验、挂载表读取、子进程创建、进度消息、超时及子进程回收。`setns`、`mount`、`umount2` 固定返回成功。构建时在临时副本中将命名空间描述符的打开路径替换为 `/dev/null`，屏蔽目标处置调用，检测到未识别的调用方式则中止构建。规则中的路径不会被挂载或创建。

仅使用已审查的本地提交和工作树。需要 Python 3.9+、Git、JDK 17 或 21、Android SDK 35、Build Tools 36.0.0、NDK 27.0.12077973、Android 10+ arm64 隔离设备。可通过 `--sdk` 和 `--ndk` 覆盖 SDK 路径和 NDK 版本。

```powershell
$probe = 'scripts/device/mount-stress/run.py'
python -B -m unittest discover -s scripts/device/mount-stress
python -B $probe
python -B $probe --build --baseline efd19894
```

默认只打印参数。`--build` 只在本地构建，将 Git 基线和当前工作树的结果分别放到 `build/mount-stress/baseline`、`build/mount-stress/current`。源代码变更后重新构建。`--execute` 需显式指定设备序列号，仅允许 UID 2000，不使用 Root。每次执行创建独占的 `/data/local/tmp/mc-mount-stress-<随机值>`，结束时仅删除此次推送的两个文件并尝试移除空目录。断联或强制中止可能残留临时目录。

```powershell
$serial = '<隔离设备序列号>'
foreach ($pressure in 'none','gc','fd','both') {
    foreach ($variant in 'baseline','current') {
        python -B $probe --serial $serial --execute --variant $variant `
            --iterations 40 --pressure $pressure --plan both > "$env:TEMP/mount-$variant-$pressure.jsonl"
        Write-Host "$variant $pressure 退出码 $LASTEXITCODE"
    }
}
```

`--pressure` 可分别请求 GC 并分配内存、并发打开和关闭 `/proc/self/fd` 目录、两者同时或不加压。`--plan empty` 仅传空规则，`rules` 每次传两条重复规则，`both` 从空规则开始交替执行。默认 40 次是总数。默认整轮上限 90 秒，可通过 `--seconds` 修改，不更改事务本身的时间预算。

每行 JSON 保存构建标识、规则类型、GC 请求和目录打开关闭累计次数、完整 JNI 调用耗时 `wallUs`，以及原生事务的 `elapsedMs`、阶段和错误状态。`gcRequests` 仅代表已返回的 `System.gc()` 调用数。首次事务失败即停止并返回 1，缺少样本或执行异常也不能计作通过。对于提前结束的样本，按实际次数和首个失败位置报告，不直接比较整轮平均值。区分 `childSignal` 和 `targetDisposition`，夹具不对目标发信号。

在模拟挂载下复现超时可排除本次样本被真实挂载调用阻塞，仍需结合线程栈辨别 ART、分配器和其他等待。夹具未复现不能排除生产故障。夹具不验证真实卷、FUSE 行为、跨 UID 权限、实际回滚结果或目标处置。

## 无效规则的事务边界

```powershell
python -B $probe --serial $serial --execute --variant current --plan invalid
```

该计划仅对当前版执行，自动关闭压力并固定运行 10 项。覆盖 `/storage/`、尾斜杠、嵌入 NUL、空来源或目标元素、超长路径、数组长度不同、第二项目标错误及空数组引用。夹具保留真实 JNI 调用，在本地临时副本中为 `sys_fork()` 入口增加计数。每行应为 `success=false`、`phaseName=prepare`、`namespaceDirty=false`、`forkCalls=0`，同时核对阶段码、错误码、原始零基索引和目标未被处置。全部 `mismatches` 为空且实际样本数完整时返回 0。
