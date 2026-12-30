package dev.ahpclient.http

import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

/**
 * Makes the call and gives what [read] took from its response. Cancelling the coroutine cancels the HTTP call, a body being read included.
 *
 * [read] runs on OkHttp's own thread, and the response is closed there: OkHttp answers as soon as the headers are in, so reading (or
 * closing) the body is still network I/O, and in the caller's context that is NetworkOnMainThreadException for a caller on Android's main
 * thread. For that reason no function here hands an open [Response] back to the caller, and none should. [read] must not touch the UI.
 */
internal suspend fun <T> Call.awaitRead(read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val value = try {
                response.use(read)
            } catch (e: Throwable) {
                // Everything, not only IOException: OkHttp reports nothing more after onResponse, so the caller would wait for ever.
                if (continuation.isActive) continuation.resumeWithException(e)
                return
            }
            continuation.resume(value)
        }
    })
}
