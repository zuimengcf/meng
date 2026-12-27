package io.localsync.send
import io.localsync.net.KernelPaths

import io.localsync.net.PeerAddr
import io.localsync.net.RpcClient
import io.localsync.net.RpcException
import io.localsync.net.RpcServer
import io.localsync.net.wireGson
import java.util.UUID

/**
 *   POST /localsync/send/msg    MsgReq    -> MsgResp
 *   POST /localsync/send/batch  MsgReq[]  -> MsgResp
 */
data class MsgReq(
    val msgId: String = "",
    /** "text" | "link" */
    val type: String = "text",
    val text: String = "",
    val senderName: String = "",
    val ts: Long = 0
)

data class MsgResp(val ok: Boolean = false, val accepted: Int = 0, val dup: Boolean = false, val deliveredAt: Long = 0)

data class IncomingMessage(
    val msgId: String,
    val senderId: String,
    val senderName: String,
    val type: String,
    val text: String,
    val ts: Long,
    val path: String? = null
)

object MsgPaths {
    const val MSG = "/localsync/send/msg"
    const val BATCH = "/localsync/send/batch"
    const val MAX_TEXT = 64 * 1024
    const val MAX_BATCH = 64
    const val DEDUP = 1024
    const val MAX_MSG_BODY = 128 * 1024 + 4 * 1024
    const val MAX_BATCH_BODY = MAX_BATCH * (MAX_TEXT + 1024) + 64 * 1024
}

class MsgReceiver(
    private val onMessage: (IncomingMessage) -> Unit,
    private val seenBefore: (peer: String, msgId: String) -> Boolean = { _, _ -> false },
    private val now: () -> Long = System::currentTimeMillis,
    private val paths: KernelPaths = KernelPaths.DEFAULT
) {
    private val seen = object : LinkedHashMap<String, Boolean>(MsgPaths.DEDUP, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > MsgPaths.DEDUP
    }

    fun install(rpc: RpcServer) {
        rpc.secureRoute(paths.msg, maxBody = MsgPaths.MAX_MSG_BODY) { ctx, body ->
            val m = wireGson.fromJson(String(body, Charsets.UTF_8), MsgReq::class.java) ?: throw RpcException(400, "empty")
            val n = accept(ctx.peerId, m)
            json(MsgResp(true, n, dup = n == 0, deliveredAt = now()))
        }
        rpc.secureRoute(paths.batch, maxBody = MsgPaths.MAX_BATCH_BODY) { ctx, body ->
            val list = wireGson.fromJson(String(body, Charsets.UTF_8), Array<MsgReq>::class.java)?.toList().orEmpty()
            if (list.size > MsgPaths.MAX_BATCH) throw RpcException(413, "too many messages")
            list.forEach { validate(it) }
            val n = list.sumOf { accept(ctx.peerId, it) }
            json(MsgResp(true, n, dup = list.size == 1 && n == 0, deliveredAt = now()))
        }
    }

    private fun validate(m: MsgReq) {
        if (m.msgId.isEmpty() || m.msgId.length > 64) throw RpcException(400, "bad msgId")
        if (m.type != "text" && m.type != "link") throw RpcException(400, "bad type")
        if (m.text.toByteArray(Charsets.UTF_8).size > MsgPaths.MAX_TEXT) throw RpcException(413, "text too long")
    }

    private fun accept(peer: String, m: MsgReq): Int {
        validate(m)
        val fresh = synchronized(seen) { seen.put("$peer|${m.msgId}", true) == null }
        if (!fresh) return 0
        if (runCatching { seenBefore(peer, m.msgId) }.getOrDefault(false)) return 0
        runCatching { onMessage(IncomingMessage(m.msgId, peer, m.senderName, m.type, m.text, m.ts)) }
        return 1
    }

    private fun json(o: Any) = wireGson.toJson(o).toByteArray(Charsets.UTF_8)
}

class MsgSender(private val rpc: RpcClient, private val myName: () -> String, private val now: () -> Long,
    private val paths: KernelPaths = KernelPaths.DEFAULT) {
    fun send(peer: PeerAddr, text: String, type: String = "text", msgId: String = UUID.randomUUID().toString()): MsgResp {
        val req = MsgReq(msgId, type, text, myName(), now())
        return wireGson.fromJson(String(rpc.call(peer, paths.msg, wireGson.toJson(req).toByteArray()), Charsets.UTF_8), MsgResp::class.java)
    }

    fun sendBatch(peer: PeerAddr, texts: List<String>, msgIds: List<String>? = null): MsgResp {
        val list = texts.mapIndexed { i, t -> MsgReq(msgIds?.getOrNull(i) ?: UUID.randomUUID().toString(), "text", t, myName(), now()) }
        return wireGson.fromJson(String(rpc.call(peer, paths.batch, wireGson.toJson(list).toByteArray()), Charsets.UTF_8), MsgResp::class.java)
    }
}
