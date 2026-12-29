# B03 双进程隔离挂载复测

本夹具只验证真实内核挂载、两个进程各自看到的目录身份，以及单个事务失败回滚后的恢复。它调用生产 `Mount::execute_mount_child`，跳过 JNI 参数准备、服务层策略调度及目标处置。重试由夹具显式发起，服务的自动重试、PID 复用和不可读状态需要另用 JVM 测试验证。

## 执行

需要 Python 3.9+、Android NDK 27.0.12077973、arm64 Android 设备、ADB shell UID 2000、已授权的 `su -c` 和可用的挂载命名空间。可用 `--sdk` 指定 SDK 根目录。默认仅展示帮助，`--build` 在本机临时目录编译并删除产物，`--execute` 会重新编译并访问明确指定的设备。

```powershell
python -B scripts/device/mount-pair/run.py
python -B scripts/device/mount-pair/run.py --build
python -B scripts/device/mount-pair/run.py --serial '<设备序列号>' --execute
```

复用 [单进程夹具](../../../app/src/test/cpp/mount_namespace_test.cpp) 的路径白名单、命名空间切换及事务监督入口。两个长驻工作进程各自创建独立挂载命名空间，设置递归私有传播后才允许挂载。同一轮的来源与目标全部位于独占的 `/data/local/tmp/mc-ns-XXXXXX` 随机目录。每次事务结束后两个进程重新读取目标的设备号及 inode，协调进程核对双方的命名空间和自身视图。

| 顺序 | 首进程、次进程的预期最终视图 |
| --- | --- |
| 初始空计划 | 原目录、原目录 |
| 正向绑定 | A、原目录 → A、A |
| 反向同目标换源 | A、B → B、B |
| 仅重挂首进程 | B、B |
| 首进程更新，次进程来源缺失 | A、B → A、原目录，要求次进程返回 `mount_rule`、ENOENT、索引 0、无污染 |
| 仅重试次进程 | A、A |
| 逐个撤销最后规则 | A、原目录 → 原目录、原目录 |

运行成功应出现 `PASS mount pair` 并返回 0。退出时等待两个进程结束，再按创建顺序逆序移除空目录，只删除本次推送的可执行文件。异常断联或设备掉电可能遗留随机目录。测试不会修改业务应用的规则、权限、目录或服务。
