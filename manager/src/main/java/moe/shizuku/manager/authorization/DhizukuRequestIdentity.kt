package moe.shizuku.manager.authorization

/** Direct API requests may target only the verified caller. When Android withholds
 * identity, an installed single-package UID is just a proposed user-consent target. */
internal object DhizukuRequestIdentity {
    fun matchesVerifiedCaller(
        requestedUid: Int, requestedPackage: String?, callerUid: Int?, callerPackage: String?
    ): Boolean = callerUid != null && callerPackage != null &&
        (requestedUid == -1 || requestedUid == callerUid) &&
        (requestedPackage.isNullOrEmpty() || requestedPackage == callerPackage)

    fun unverifiedTarget(requestedPackage: String?, packagesForUid: List<String>): String? =
        packagesForUid.singleOrNull()?.takeIf {
            requestedPackage.isNullOrEmpty() || requestedPackage == it
        }
}
