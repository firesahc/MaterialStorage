#pragma once

#include <jni.h>
#include <string>

namespace bpf_hook {

    std::string Hook(void *handle, bool fuseLibraryMapped);

    void setMountPoint(JNIEnv *env, jclass clazz, jobjectArray value);

    void setRecordExternalAppSpecificStorage(JNIEnv *env, jclass clazz, jboolean value);

    /** 最后一个参数保留旧 JNI 签名，不参与当前策略。 */
    void commitPolicy(JNIEnv *env, jclass clazz, jobjectArray value, jboolean record,
                      jboolean block_all);
}  // namespace bpf_hook
