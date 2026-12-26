package me.gm.cleaner.runtime.server.process;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot;

/** 按策略快照身份缓存整组映射。已取得的映射在失效后仍可安全读完。 */
final class PolicyMappingCache<T> {
    private record Entry<T>(RedirectPolicySnapshot policy, T maps) {}

    private final AtomicReference<Entry<T>> published = new AtomicReference<>(new Entry<>(null, null));
    private final Supplier<RedirectPolicySnapshot> policy;
    private final Function<RedirectPolicySnapshot, T> build;

    PolicyMappingCache(Supplier<RedirectPolicySnapshot> policy, Function<RedirectPolicySnapshot, T> build) {
        this.policy = policy;
        this.build = build;
    }

    void invalidate() {
        // 每次使用新对象，即使首次建表尚未发布，也能阻止安装事件之前的结果迟到覆盖。
        published.set(new Entry<>(null, null));
    }

    T current() {
        final var entry = published.get();
        if (entry.policy == policy.get()) return entry.maps;
        synchronized (this) {
            while (true) {
                final var previous = published.get();
                final var requested = policy.get();
                if (previous.policy == requested) return previous.maps;
                final var result = build.apply(requested);
                if (requested != policy.get()) continue;
                if (published.compareAndSet(previous, new Entry<>(requested, result))
                        && requested == policy.get()) return result;
            }
        }
    }
}
