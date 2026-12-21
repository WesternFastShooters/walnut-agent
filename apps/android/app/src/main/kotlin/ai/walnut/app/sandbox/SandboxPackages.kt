package ai.walnut.app.sandbox

/**
 * Packages pre-installed inside the bundled Alpine 3.22.7 rootfs (`assets/runtime/rootfs.tar.xz`).
 * Kept in sync with `sandbox-tools/build-runtime.py` (`WANT`) and verified by `BundledRuntimeTest`.
 */
val SANDBOX_PACKAGES: List<String> = listOf(
    "python3", "nodejs", "npm", "py3-pillow", "py3-pypdf", "tzdata",
    "py3-pip", "py3-setuptools", "py3-wheel", "py3-packaging",
    "poppler-utils", "font-wqy-zenhei", "fontconfig",
    "curl", "unzip", "zip", "git", "jq",
)
