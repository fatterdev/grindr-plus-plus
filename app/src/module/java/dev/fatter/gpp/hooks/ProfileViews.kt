package dev.fatter.gpp.hooks

import dev.fatter.gpp.core.logd
import dev.fatter.gpp.core.mapping.MappingDictionary
import dev.fatter.gpp.utils.Hook
import dev.fatter.gpp.utils.RetrofitUtils
import dev.fatter.gpp.utils.RetrofitUtils.isPOST
import dev.fatter.gpp.utils.SoftSkipException

class ProfileViews : Hook(
    "Profile views",
    "Don't let others know you viewed their profile"
) {
    /**
     * 26.16.1 and older: `com.grindrapp.android.api.ProfileRestService`.
     * 26.25.0 (197500): `djn` — `v5/views/{profileId}` is the only profile-view
     * route left (`v4/views/{profileId}` and `v4/views` are gone).
     */
    private val profileRestService: String
        get() = MappingDictionary.resolveOptional(
            "ProfileViews.ProfileRestService",
            "com.grindrapp.android.api.ProfileRestService"
        )

    /** Kept for older hosts; only [v5Path] exists on 197500. */
    private val v4ViewPath = "v4/views/{profileId}"
    private val v5Path = "v5/views/{profileId}"
    private val v4ViewsPath = "v4/views"
    private val suppressedPaths = setOf(v4ViewPath, v5Path, v4ViewsPath)

    override fun init() {
        val serviceName = profileRestService
        if (serviceName.isEmpty()) {
            throw SoftSkipException("ProfileViews: no ProfileRestService remap")
        }

        val profileRestServiceClass = findClass(serviceName)

        // 197500 creates its service proxies eagerly (DI graph), so the old
        // Retrofit#create wrapping would miss them. registerServiceInterceptor
        // hooks the proxy InvocationHandler on the new stack and wraps
        // create() on legacy Retrofit.
        RetrofitUtils.registerServiceInterceptor(profileRestServiceClass) { call ->
            val path = suppressedPaths.firstOrNull { call.method.isPOST(it) }
            if (path == null) {
                RetrofitUtils.UNHANDLED
            } else {
                logd("ProfileViews: suppressed POST $path")
                RetrofitUtils.createSuccess(Unit)
            }
        }
    }
}
