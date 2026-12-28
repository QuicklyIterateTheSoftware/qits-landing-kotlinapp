package eu.wohlben.qits.landing.tunnel

import okhttp3.Call
import okhttp3.EventListener
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The calls of a client that are not over yet. OkHttp's dispatcher forgets a call once its headers are there; here
 * it counts until its body is read or closed, as an update that is being downloaded.
 */
class CallsUnderWay : EventListener() {
    private val calls: MutableSet<Call> = ConcurrentHashMap.newKeySet()

    val none: Boolean get() = calls.isEmpty()

    override fun callStart(call: Call) {
        calls += call
    }

    override fun callEnd(call: Call) {
        calls -= call
    }

    override fun callFailed(call: Call, ioe: IOException) {
        calls -= call
    }
}
