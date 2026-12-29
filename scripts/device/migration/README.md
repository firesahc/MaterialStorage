# 文件迁移真机验证

先在仓库根目录构建当前 Debug APK。探针编译使用同一次构建产生的 common 接口，运行时加载 APK 内实际的 Kotlin 实现和 `libstorage.so`。需要 Python 3.9+、JDK 17 或 21、Android SDK 35、Build Tools 36.0.0 和 ADB。SDK 位置从 `ANDROID_HOME` 或 `local.properties` 获取，可用 `--sdk` 指定。

~~~powershell
./gradlew.bat :app:assembleDebug
python -B scripts/device/migration/run.py
python -B scripts/device/migration/run.py --build
python -B scripts/device/migration/run.py --execute --serial '<设备序列号>'
~~~

默认预演，`--build` 仅在本地编译探针。只有显式指定 `--execute` 和序列号才会访问设备。脚本校验 shell UID 2000，独占创建 `/data/local/tmp/mc-migration-<随机串>`，推送只读 APK 与探针，用 `app_process` 调用迁移接口。无需 Root、安装、重启或业务文件。探针只清理预先列出的临时文件和空目录，断线或强制退出时可能留下打印的测试目录。

验证主备来源选择、同卷文件和目录移动、目标冲突、路径关系、中文和增补字符、内嵌 NUL、重复执行、硬链接、符号链接、显式复制与部分复制。双线程争抢同一目标 32 次，逐次检查胜方文件内容和败方来源。成功需退出码为零且输出 `MIGRATION_OK`。设备拒绝创建硬链接时单独报告跳过。该探针不覆盖 UI、Binder 或媒体刷新。

在用户 0 的设备上额外指定 --volume，探针会在 /storage/emulated/0/Download 下独占创建随机隐藏目录，检查从 /data/local/tmp 到模拟卷的真实跨卷复制和同卷移动。该卷不支持拒绝覆盖的重命名时，必须验证独占复制及来源保留。测试结束只清理探针创建的两个文件和空目录。

若 shell 创建硬链接时发生 `AccessDeniedException`，探针会明确打印 `SKIP hard link`，并用完全相同的主备路径验证去重。此时即使探针成功，也不能认定不同路径的硬链接验证通过。
