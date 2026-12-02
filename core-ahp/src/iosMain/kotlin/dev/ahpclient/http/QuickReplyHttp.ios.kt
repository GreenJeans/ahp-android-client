package dev.ahpclient.http

import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionTaskDelegateProtocol
import platform.darwin.NSObject

/**
 * Declines every redirect, so the 3xx itself is what the request returns. Without it NSURLSession follows redirects and re-sends the
 * API key headers and body to an address that [dev.ahpclient.state.QuickReplies.endpointRefusal] never checked.
 */
private class DeclineRedirects : NSObject(), NSURLSessionTaskDelegateProtocol {
    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) {
        completionHandler(null)
    }
}

/** Its own session, so GitHub sign-in and Dev Tunnels keep the shared [IosHttpTransport] and its redirect behaviour. */
actual fun quickReplyHttpTransport(): HttpTransport = IosHttpTransport(
    NSURLSession.sessionWithConfiguration(
        NSURLSessionConfiguration.ephemeralSessionConfiguration(),
        delegate = DeclineRedirects(),
        delegateQueue = null,
    ),
)
