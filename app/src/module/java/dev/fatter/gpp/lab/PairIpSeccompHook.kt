package dev.fatter.gpp.lab

/**
 * LAB ONLY: JNI entry for the seccomp supervisor
 * (`libgpp_pairip_seccomp.so`, built from `app/src/main/cpp/gpp_pairip_seccomp.c`).
 *
 * - [install] keeps the original map_files/status hook (fd-shift lab).
 * - [installMapsLog] logs /proc opens and readlinkat results (discovery).
 * - [installMapsSanitizer] hides injected mappings from maps/smaps/map_files.
 */
object PairIpSeccompHook {
    external fun install(stockPath: String)
    external fun installMapsLog()
    /**
     * Install the maps sanitizer. Returns:
     * `0` = user-notification backend installed,
     * `-1` = unsupported (kernel <5, no NEW_LISTENER),
     * `-2` = install failed (pipe/thread/filter).
     *
     * [rules] is the pack rule bitmask (`0` = native default); [dump] and
     * [prctlSeccomp] are the pack flags. The `gpp.mapsan.*` system properties
     * remain lab overrides.
     */
    external fun installMapsSanitizer(
        stockPath: String,
        moduleApkPath: String,
        rewriteMapFiles: Boolean,
        rules: Int,
        dump: Boolean,
        prctlSeccomp: Boolean,
    ): Int
    external fun setComm(name: String)
}
