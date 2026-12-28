# 存活进程的目录映射采样

使用 Python 3.8+。设备需已解锁且允许 ADB shell 调用 `su`。默认预览参数，加 `--execute` 后才访问设备。脚本不启动或重启应用，不写入设备，不变更权限和规则。

```powershell
$probe = 'scripts/device/live-mount/check.py'
python -B $probe --serial SERIAL --user 10 --package com.example `
    --process com.example --process com.example:push `
    --source MCTest/Backing --target MCTest/Visible --execute
python -B -m unittest discover -s scripts/device/live-mount
```

来源和目标都相对 `/storage/emulated/<用户 ID>`。`--process` 可重复，按传入顺序采样。每个进程名在目标包所属 UID 下必须恰好匹配一个 PID。首尾复核 PID、UID、启动时刻、挂载命名空间和 `/data/media/<用户 ID>` 两个目录的属性。采样前后分别运行，比较 JSON 中的 `physical` 和每个进程的 `pid`、`uid`、`startTicks`、`namespace`。跨重启不能用进程身份判断热切换。日志含设备及路径信息，请保存在仓库外。

实际采样时退出码 0 表示各进程命名空间内两处目录的设备号和 inode 均相同，1 表示至少一个不相同，2 表示参数或采样异常。适用于已知来源未被另行覆盖的简单绑定。多个进程依次读取，结果只反映各自采样时刻，不能证明复杂挂载的最终可见层、应用读写权限或切换期间从未中断。
