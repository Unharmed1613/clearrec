package eu.clearrec.app.cloud

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.Executors

class Request(private val exchange: HttpExchange) {
    val method: String = exchange.requestMethod
    val path: String = exchange.requestURI.path
    val fields: Map<String, String> = fieldsOf(exchange.requestURI.rawQuery.orEmpty())
    val body: ByteArray = exchange.requestBody.readBytes()
    val text get() = String(body)
    fun header(name: String): String? = exchange.requestHeaders.getFirst(name)

    companion object {
        fun fieldsOf(text: String) = text.split('&').filter { '=' in it }.associate {
            val (name, value) = it.split('=', limit = 2)
            URLDecoder.decode(name, "UTF-8") to URLDecoder.decode(value, "UTF-8")
        }
    }
}

/** [dropped]: the request arrives, but its answer is lost. */
class Answer(
    val status: Int = 200, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap(), val dropped: Boolean = false,
) {
    constructor(status: Int, text: String) : this(status, text.toByteArray())
}

class FakeServer(private val answer: (Request) -> Answer) : AutoCloseable {
    val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = threads
        createContext("/") { exchange ->
            exchange.use {
                val request = Request(it).also(requests::add)
                val answer = answer(request)
                if (answer.dropped) throw java.io.IOException("Dropped")
                for ((name, value) in answer.headers) it.responseHeaders.add(name, value)
                it.sendResponseHeaders(answer.status, if (answer.body.isEmpty()) -1 else answer.body.size.toLong())
                if (answer.body.isNotEmpty()) it.responseBody.write(answer.body)
            }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }
}

class FakeTokens : CloudTokens {
    var token = "old"
    override suspend fun access() = token
    override suspend fun renewed(old: String): String {
        token = "new"
        return token
    }
}
