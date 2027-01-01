package app.linkpoint.core.net

/**
 * Compatibility alias subclass retained for existing Apple callers and tests
 * (such as `CFNetworkHttpKeepAliveTest`) after migrating the Apple HTTP
 * transport from deprecated `CFReadStreamCreateForHTTPRequest` to
 * [NSURLSessionHttp].
 */
class CFNetworkHttp : NSURLSessionHttp()
