# 旧文件工厂下线兼容验证

使用 Python 3.9+、JDK 17 或 21、Android SDK 35、Build Tools 36.0.0 和 ADB。在仓库根目录执行以下命令。默认只预演，--build 只编译探针，执行需要明确指定序列号和 --execute。

~~~powershell
./gradlew.bat :app:assembleDebug
python -B scripts/device/retired-services/run.py
python -B scripts/device/retired-services/run.py --build
python -B scripts/device/retired-services/run.py --execute --serial '<设备序列号>'
~~~

探针用 shell UID 2000 在 /data/local/tmp 下创建独占随机目录，以 app_process 加载真实 Debug APK 及 libstorage.so。它只在同一进程创建未发布的 CleanerService，按 FIRST_CALL_TRANSACTION 加 AIDL 编号直接发起 Parcel 事务。退出时清理自建文件和空目录。中途断连可能残留打印出的工作目录。

23、24 必须抛出 UnsupportedOperationException。25、26 读取并核对文件模型和列表，27、28、39 检查移动、复制和备源迁移的结果与文件内容。成功需要输出 STUB_OK 且退出码为零。该测试不连接业务服务，不安装应用，不验证跨进程异常传输、其他 UID 的鉴权或旧客户端行为。
