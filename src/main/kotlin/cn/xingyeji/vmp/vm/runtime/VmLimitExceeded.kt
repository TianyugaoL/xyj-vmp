package cn.xingyeji.vmp.vm.runtime

/** Keep the host exception message compatible. CLI reports add the quota context. */
class VmLimitExceeded internal constructor(
    message: String,
    val option: String,
    val resource: String,
    val unit: String,
    val used: Long,
    val requested: Long,
    val limit: Long
) : IllegalStateException(message)
