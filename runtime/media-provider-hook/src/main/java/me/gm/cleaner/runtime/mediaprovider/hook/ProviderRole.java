package me.gm.cleaner.runtime.mediaprovider.hook;

enum ProviderRole {
    HOST, AUXILIARY, UNKNOWN;

    static ProviderRole resolve(String declaredProcess, String currentProcess) {
        if (declaredProcess == null || currentProcess == null) return UNKNOWN;
        return declaredProcess.equals(currentProcess) ? HOST : AUXILIARY;
    }
}
