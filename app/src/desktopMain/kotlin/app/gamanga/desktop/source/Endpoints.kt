package app.gamanga.desktop.source

import java.net.ConnectException
import java.net.UnknownHostException
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpTimeoutException

/**
 * 传输层连接失败判定（区分连接超时/DNS 失败与已收到 HTTP 响应的业务错误）。
 */
internal fun isConnectionFailure(e: Throwable): Boolean {
    // 已收到HTTP响应：正文里的timeout/connect不是传输层连接失败。
    if (e is HttpException) return false
    if (e is ConnectException || e is UnknownHostException ||
        e is HttpConnectTimeoutException || e is HttpTimeoutException
    ) {
        return true
    }
    val msg = (e.message ?: "").lowercase()
    return msg.contains("handshake") || msg.contains("timed out") ||
        msg.contains("timeout") || msg.contains("unknownhost") ||
        msg.contains("unresolved") || msg.contains("no route") ||
        msg.contains("connect")
}
