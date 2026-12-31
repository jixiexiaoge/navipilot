package com.navipilot.amap2tesla.privileged;

/**
 * 只读 logcat 特权服务（8877 数据源）。
 *
 * 刻意与 [IPrivilegedDisplayService] **完全分离**：
 * - 不同 AIDL 接口、不同 UserService tag、独立进程；
 * - 不改投屏服务的接口，不动 INTERFACE_VERSION，投屏链路零影响；
 * - 只提供有界读取，任何写操作都不暴露。
 *
 * 为什么不用 Shizuku.newProcess：13.1.5 里它是 private + deprecated，计划 14 移除；
 * bindUserService 是官方长期支持的方式。
 */
interface IPrivilegedLogcatService {
    /** 握手：返回 uid/接口版本，供 app 判断特权进程是否就绪。 */
    String probe();

    /**
     * 有界读取 logcat 主缓冲。
     *
     * @param maxLines 最多返回多少行（有界，防止一次回传撑爆 Binder）
     * @param tagFilter 空格分隔的 tag 白名单；为空则不过滤（-v threadtime 全量）
     * @return 纯文本（每行一条），失败返回 "ERROR: ..." 前缀串
     */
    String readLogcat(int maxLines, String tagFilter);
}
