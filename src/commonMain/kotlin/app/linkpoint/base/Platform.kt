package app.linkpoint.base

/**
 * Name of the platform this build of linkpoint-base is running on.
 *
 * This is the founding expect/actual seam. Every platform difference in
 * the base (UDP sockets, HTTP, hashing, clock, file storage) is expressed
 * this way — an expect declaration in commonMain with one actual per
 * platform family — never as a platform import in shared code.
 * See docs/LANGUAGE.md.
 */
public expect fun platformName(): String
