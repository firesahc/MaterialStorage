package me.gm.cleaner.runtime.mediaprovider.hook.media;

/** 打开流程的线程局部栈。读操作和未知模式也必须遮蔽外层写请求。 */
final class MediaOpenScope {
    private final ThreadLocal<Frame> current = new ThreadLocal<>();

    private static final class Frame {
        final Frame previous;
        final Object call, provider, uri;
        final int uid;
        final boolean write;

        Frame(Frame previous, Object call, Object provider, Object uri, int uid, String mode) {
            this.previous = previous;
            this.call = call;
            this.provider = provider;
            this.uri = uri;
            this.uid = uid;
            write = "w".equals(mode) || "wt".equals(mode) || "wa".equals(mode)
                    || "rw".equals(mode) || "rwt".equals(mode);
        }
    }

    void enter(Object call, Object provider, Object uri, int uid, String mode) {
        current.set(new Frame(current.get(), call, provider, uri, uid, mode));
    }

    void leave(Object call) {
        final Frame top = current.get();
        if (top == null || top.call != call || top.previous == null) current.remove();
        else current.set(top.previous);
    }

    boolean matches(Object provider, Object uri, int uid, boolean write, boolean emptyExtras) {
        if (!write || !emptyExtras) return false;
        final Frame top = current.get();
        // 已确认的 helper 将同一 Uri 对象直接传给 checkAccess。
        return top != null && top.write && top.uid == uid
                && top.provider == provider && uri != null && top.uri == uri;
    }
}
