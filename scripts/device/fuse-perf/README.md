# FUSE 文件访问与挂载切换探针

仅在授权的隔离测试设备使用。安装包 `dev.mcperfprobe.batch01` 标记为 testOnly，仅访问自己的外部缓存。需要 PowerShell 7、JDK 17 或 21、Android SDK Platform 35、Build Tools 36.0.0、ADB 和已批准的 shell Root。脚本不会修改记录开关、系统设置或业务应用数据。

## 启动

从仓库根目录执行。默认演练不调用 adb。实际执行需显式提供设备、当前已解锁的测试用户和 `-Execute`。安装、创建、清理、卸载等操作还需 `-AllowWrite`。部分 ROM 的分身用户不能切换为前台用户，无法完成该项时保留未验证状态。

```powershell
$run = './scripts/device/fuse-perf/run.ps1'
& $run -Action Stat
pwsh -File scripts/device/fuse-perf/build.ps1
$d = @{ Serial = '<serial>'; UserId = 0; Execute = $true }
& $run @d -Action Install -AllowWrite
& $run @d -Action Start
```

构建输出位于 `build/fuse-perf/probe.apk`。默认使用本机 Android Debug 证书，缺失时生成独立测试密钥。仅在确认旧版为同一测试包且需要覆盖时加 `-Replace`。记录输出中的 PID、UID 和进程启动时刻。Start 之后只用广播投递命令，不重启应用。接收端要求发送者持有系统 DUMP 权限，禁止同时执行多轮。测试期间请保留 Activity，不要按返回键退出。

## 负载

先在关闭专属目录记录的直接访问组 Seed。每个深度需分别创建样本。默认深度 2 对应 `cache/mc-perf/imgN`，深度 1 对应 `cache/imgN`，深度 4 对应 `cache/mc-perf/d3/d4/imgN`。文件内容为单字节 42。旧空样本会补写，进行跨版本比较时需说明内容差别。写入事件测试使用与每轮唯一标签对应的临时路径。

```powershell
$d.ExpectedPid = 12345 # 替换为 Start 实际 PID
$d.ExpectMount = 'Direct'
& $run @d -Action Seed -Count 10000 -AllowWrite
& $run @d -Action Stat -Count 10000 -Label direct
& $run @d -Action Same -Count 1000
& $run @d -Action Missing -Count 1000
& $run @d -Action Attr -Count 1000
& $run @d -Action Read -Count 1000
foreach ($n in 1,4,8,16) { & $run @d -Action Stat -Count 1000 -Threads $n }
foreach ($op in 'Create','Rename','Directory','Write') {
    & $run @d -Action $op -Count 5 -AllowWrite
}
```

| 场景 | 参数与口径 |
|---|---|
| T01 | Same，反复检查 img0 |
| T02 | Stat，同目录不同文件的 File.isFile() |
| T03 | 各深度 1、2、4、6、8 的 Seed 和 Stat，传 `-Depth` |
| T04 | Missing，唯一不存在路径，只接受 ENOENT |
| T05 | Attr，Os.stat 并校验长度 |
| T06 | Read，打开、读取 1 字节、校验、关闭 |
| T07 | Create，独占创建再删除 |
| T08 | Rename，创建、改名、删除 |
| T09 | Directory，创建目录、改名、删除目录 |
| T10 | Stat，1、4、8、16 线程分摊相同总次数 |

Write 是补充功能检查，依次执行创建、写入、读回、重命名及删除。每个样本计时覆盖该行动的一次完整操作组合。Rename 的分位数不能当作单次 rename 系统调用耗时。每轮输出线程 TID、总样本数、成功数、P50/P95/P99、最大值、整轮墙钟耗时，均以纳秒计，任一操作失败即拒绝该轮。命令超时不会杀死仍在执行的进程，先核对日志再继续。

## 串行分段

每次切换挂载后先按同一深度与线程数预热一轮 Stat，等待 MediaProvider 线程池稳定。终端一用 `-DelayMs` 提前创建工作线程，在延时结束前到终端二开始采集。核对分析输出的 TID 与探针日志一致。仅对默认深度、串行、成功的 Stat 使用当前四层严格匹配。其他负载使用探针本身的时延和结果，不套用四层模板。

```powershell
& $run @d -Action Stat -Label trial -DelayMs 7000 -Count 10000
# 终端二，替换 serial 和 PID。每轮使用全新的输出文件名
python scripts/device/fuse-perf/capture.py --serial SERIAL --pid 12345 --seconds 12 --out trial.trace --execute
python scripts/device/fuse-perf/analyze.py trial.trace --out trial.csv
```

采集端面向 arm64 的独立 tracefs 实例，需要 Root 和对应内核事件。分析结果按时间窗口与 FUSE 文件描述符筛选，不保证按请求唯一编号配对。记录总成功数、异常数、读取次数及严格入选数。没有可验证的工作线程、丢事件、PID 变化或覆盖率低时，不将缺失采样解释为零耗时。对照组可能只有探针耗时有效。保留原始日志和未开启采集时的同负载对照。

采集使用固定 TID 过滤，首尾从 /proc 核对正在阻塞于 read(/dev/fuse) 的线程，以识别整轮空闲的工作线程。新版分析要求探针工作线程已在起始过滤列表中。结束时 MediaProvider 有任何未覆盖线程也会拒绝该轮，包括可能与 FUSE 无关的新增线程。请重新预热并用新文件名复测。首尾快照无法排除窗口内新建又退出的线程，旧 trace 也无法补做覆盖核对。报告中的 no_read 仅表示相应窗口内未观测到工作线程读取。

## T11 与 T12

1. T11 保持服务和共享记录开启、探针无规则，记录原始配置。在管理端手动切换专属目录记录，依次执行关、开、关，另测应用排除名单的加入与移除。每次等待策略生效，核对服务状态、策略代次与 Hook 已应用代次。每次切换后用同一 `-ExpectedPid` 执行 Check 和 Stat，按预期切换 `-ExpectMount Direct` 或 `Fuse`。比较前后 PID、UID、启动时刻，进程变化按冷启动另计。若超时保留结果，不以重启掩盖热切换失败。
2. 观察 `/storage/emulated/<user>/Android/data` 与 `/mnt/user/<user>/emulated/<user>/Android/data` 下测试包实际缓存路径。脚本按 mountinfo 父子 ID 确定覆盖后可见层，输出类型、挂载 ID、目标和根。只用 Android/data 条目数量无法区分隐藏挂载。默认 Any 仅诊断，验收时显式指定预期类型。FUSE BPF 设备另列，不能由文件系统类型推断请求进入用户态。
3. T12 对已授权的不同测试用户分别执行以上步骤。再在隔离测试用户通过管理端为探针配置测试规则，验证切换前后重定向和只读语义、规则保留及跨用户隔离。规则实际落点与保留目录应结合相邻的 [mount-probe](../mount-probe/README.md) 独立验证。创建、重命名两端、删除和目录事件按唯一标签在记录端核对，不以写入成功代替事件验收。
4. 恢复原配置，按各深度使用 `-Action Clean -Count 10000 -AllowWrite` 删除样本文件，或 `& $run @d -Action Uninstall -AllowWrite` 仅卸载该用户测试包。Clean 不递归删除目录或其他文件。探针不会清除业务数据库里的历史事件。
