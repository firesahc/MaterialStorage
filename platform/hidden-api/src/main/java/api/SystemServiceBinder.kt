package api

import android.os.IBinder
import android.os.IInterface
import android.os.RemoteException
import android.os.ServiceManager
import api.util.Logger.LOGGER

/** 只管理系统服务的生命周期。AIDL 必须拿到原始 Binder，供 Parcel 标记目标。 */
internal class SystemServiceBinder<T : IInterface>(
    private val name: String,
    private val lookup: (String) -> IBinder? = { ServiceManager.getService(it) },
    private val converter: (IBinder) -> T,
) {
    private var current: Connection? = null

    private inner class Connection(val binder: IBinder, val service: T) : IBinder.DeathRecipient {
        override fun binderDied() {
            synchronized(this@SystemServiceBinder) {
                // 死亡通知可能迟于下一次获取，即使返回同一 Binder 也只清除原连接。
                if (current === this) current = null
            }
        }
    }

    // 不持锁执行调用方的业务事务，也不在传输层重放结果未知的操作。
    @get:Synchronized
    val service: T?
        get() {
            current?.let {
                if (it.binder.isBinderAlive) return it.service
                current = null
            }
            val binder = lookup(name) ?: return null
            val next = Connection(binder, converter(binder))
            try {
                binder.linkToDeath(next, 0)
            } catch (e: RemoteException) {
                LOGGER.w(e, "linkToDeath $name failed")
                return null
            }
            if (!binder.isBinderAlive) return null
            current = next
            return next.service
        }
}
