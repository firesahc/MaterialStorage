#include <dirent.h>
#include <jni.h>
#include <sched.h>
#include <sys/mount.h>
#include <unistd.h>
#include "android-base/stringprintf.cpp"

// 夹具只模拟挂载系统调用。身份检查、fork、mountinfo 读取及父子协议沿用被测实现。
static int fake_setns(int, int) { return 0; }
static int fake_mount(const char *, const char *, const char *, unsigned long, const void *) { return 0; }
static int fake_umount2(const char *, int) { return 0; }
// 只有夹具主线程发起事务。记录真实入口调用次数，避免把子进程已回收误认为未 fork。
static int forkCalls;
#define setns fake_setns
#define mount fake_mount
#define umount2 fake_umount2
#include "ProbeMount.cpp"
#undef setns
#undef mount
#undef umount2

extern "C" JNIEXPORT jint JNICALL Java_MountStress_forkCount(JNIEnv *, jclass) {
    return forkCalls;
}

extern "C" JNIEXPORT jstring JNICALL Java_MountStress_transact(
        JNIEnv *env, jclass type, jobjectArray sources, jobjectArray targets) {
    const auto pid = getpid();
    const auto uid = getuid();
    unsigned int observed = 0;
    unsigned long long start = 0;
    if (uid != 2000 || !Mount::sample_identity(pid, &observed, &start) || observed != uid) return nullptr;
    return Mount::bind_mount_status(env, type, pid, uid, start, false, false, sources, targets);
}

extern "C" JNIEXPORT jint JNICALL Java_MountStress_churn(JNIEnv *, jclass) {
    // 与 fork 并发地复用带有 DIR* 标签的描述符。没有主动伪造或重置所有权。
    for (int i = 0; i < 64; ++i) {
        DIR *dir = opendir("/proc/self/fd");
        if (!dir || closedir(dir) != 0) return -1;
    }
    return 64;
}
