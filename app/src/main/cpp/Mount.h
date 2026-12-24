#ifndef MOUNT_H
#define MOUNT_H

#define REMOUNT_STORAGE

namespace Mount {
    bool sample_identity(int pid, unsigned int *uid, unsigned long long *start_time);
    jlongArray process_identity(JNIEnv *env, jclass clazz, jint pid, jboolean await_app);

    jboolean bind_mount(JNIEnv *env, jclass clazz, jint pid, jint uid,
                        jboolean unmountDataRestriction,
                        jboolean fuseBypass, jobjectArray jsources, jobjectArray jtargets);

    jstring bind_mount_status(JNIEnv *env, jclass clazz, jint pid, jint uid, jlong expectedStart,
                              jboolean unmountDataRestriction,
                              jboolean fuseBypass, jobjectArray jsources, jobjectArray jtargets);
}

#endif // MOUNT_H
