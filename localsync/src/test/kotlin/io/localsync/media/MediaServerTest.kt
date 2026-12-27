package io.localsync.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class MediaServerTest {

    private fun tempRoot(): File {
        val dir = File.createTempFile("media", "root")
        dir.delete()
        dir.mkdirs()
        dir.deleteOnExit()
        return dir
    }

    private fun writeMedia(dir: File, name: String, size: Int): File {
        val f = File(dir, name)
        f.parentFile?.mkdirs()
        val bytes = ByteArray(size) { (it % 251).toByte() }
        f.writeBytes(bytes)
        f.deleteOnExit()
        return f
    }

    private fun req(url: String, range: String? = null): Triple<Int, Map<String, List<String>>, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 8000
        if (range != null) c.setRequestProperty("Range", range)
        val code = try { c.responseCode } catch (e: Exception) { -1 }
        val headers = c.headerFields ?: emptyMap()
        val body = runCatching {
            (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
        }.getOrDefault(ByteArray(0))
        c.disconnect()
        return Triple(code, headers, body)
    }

    @Test
    fun servesIndexPlaylistRangeAndToken() {
        val root = tempRoot()
        writeMedia(root, "a.mp4", 300_000)
        writeMedia(root, "sub/b.mp3", 120_000)
        File(root, "note.txt").writeText("x")

        val server = MediaServer(
            roots = { listOf(MediaServer.Root("sync:1", root)) },
            token = { "" },
            idleMinutes = { 0 }
        )
        server.start(0)
        val port = server.port
        assertTrue("服务应已启动", port > 0)
        val base = "http://127.0.0.1:$port"

        try {
            val (code, _, body) = req("$base/")
            assertEquals(200, code)
            val html = String(body, Charsets.UTF_8)
            assertTrue("索引应包含 a.mp4", html.contains("a.mp4"))
            assertTrue("索引应包含 sub/b.mp3", html.contains("sub/b.mp3"))
            assertTrue("索引不该包含非媒体文件", !html.contains("note.txt"))
            assertTrue("索引应有播放列表入口", html.contains("/playlist.m3u"))

            val (mcode, mheaders, mbody) = req("$base/playlist.m3u")
            assertEquals(200, mcode)
            val m3u = String(mbody, Charsets.UTF_8)
            assertTrue("m3u 应以 #EXTM3U 开头", m3u.startsWith("#EXTM3U"))
            assertTrue("m3u 条目应为绝对地址", m3u.contains("http://127.0.0.1:$port/f/sync:1/a.mp4"))
            assertTrue("m3u 应包含子目录文件", m3u.contains("/f/sync:1/sub/b.mp3"))

            val fullUrl = "$base/f/sync:1/a.mp4"

            val (c200, h200, b200) = req(fullUrl)
            assertEquals(200, c200)
            assertEquals(300_000, b200.size)
            assertEquals("video/mp4", h200["Content-Type"]?.firstOrNull())
            assertEquals("bytes", h200["Accept-Ranges"]?.firstOrNull())

            val (c206, h206, b206) = req(fullUrl, "bytes=100000-")
            assertEquals(206, c206)
            assertEquals(200_000, b206.size)
            assertEquals(
                "bytes 100000-299999/300000",
                h206["Content-Range"]?.firstOrNull()
            )

            val (c206b, _, b206b) = req(fullUrl, "bytes=0-99")
            assertEquals(206, c206b)
            assertEquals(100, b206b.size)

            val (c206c, _, b206c) = req(fullUrl, "bytes=-500")
            assertEquals(206, c206c)
            assertEquals(500, b206c.size)
            val whole = File(root, "a.mp4").readBytes()
            assertTrue("末尾 500 字节内容应一致", b206c.contentEquals(whole.copyOfRange(whole.size - 500, whole.size)))

            val (cTrav, _, _) = req("$base/f/sync:1/..%2F..%2Fetc%2Fpasswd")
            assertTrue("路径穿越应被拒", cTrav == 403 || cTrav == 404)

            val (cRoot, _, _) = req("$base/f/nope/a.mp4")
            assertEquals(404, cRoot)
        } finally {
            server.stop()
        }
        assertTrue("stop 后应不再运行", !server.isRunning)
    }

    @Test
    fun enforcesToken() {
        val root = tempRoot()
        writeMedia(root, "song.mp3", 5_000)
        val server = MediaServer(
            roots = { listOf(MediaServer.Root("inbox", root)) },
            token = { "s3cret" },
            idleMinutes = { 0 }
        )
        server.start(0)
        val base = "http://127.0.0.1:${server.port}"
        try {
            assertEquals(401, req("$base/").first)
            val (code, _, body) = req("$base/?t=s3cret")
            assertEquals(200, code)
            val html = String(body, Charsets.UTF_8)
            assertTrue("页面链接应携带令牌", html.contains("t=s3cret"))
            assertEquals(200, req("$base/f/inbox/song.mp3?t=s3cret").first)
            assertEquals(401, req("$base/f/inbox/song.mp3?t=wrong").first)
            assertEquals(200, req("$base/t/s3cret/").first)
        } finally {
            server.stop()
        }
    }

    @Test
    fun emptyPlaylistWhenNoMedia() {
        val root = tempRoot()
        val server = MediaServer(
            roots = { listOf(MediaServer.Root("inbox", root)) },
            token = { "" },
            idleMinutes = { 0 }
        )
        server.start(0)
        try {
            val (code, _, body) = req("http://127.0.0.1:${server.port}/playlist.m3u")
            assertEquals(200, code)
            assertEquals("#EXTM3U\n#PLAYLIST:LocalSync\n", String(body, Charsets.UTF_8))
        } finally {
            server.stop()
        }
    }

    @Test
    fun nestedRootsAreNotDuplicated() {
        val parent = tempRoot()
        val child = File(parent, "sync").apply { mkdirs(); deleteOnExit() }
        writeMedia(parent, "outer.mp3", 1_000)
        writeMedia(child, "inner.mp3", 1_000)

        val server = MediaServer(
            roots = {
                listOf(
                    MediaServer.Root("inbox", parent),
                    MediaServer.Root("sync:1", child)
                )
            },
            token = { "" },
            idleMinutes = { 0 }
        )
        server.start(0)
        val base = "http://127.0.0.1:${server.port}"
        try {
            val (code, _, body) = req("$base/playlist.m3u")
            assertEquals(200, code)
            val m3u = String(body, Charsets.UTF_8)
            val innerCount = Regex("/f/sync:1/inner\\.mp3").findAll(m3u).count()
            assertEquals("inner.mp3 只应出现一次", 1, innerCount)
            assertEquals("outer.mp3 应出现一次", 1, Regex("/f/inbox/outer\\.mp3").findAll(m3u).count())

            val html = String(req("$base/").third, Charsets.UTF_8)
            assertEquals(1, Regex("/f/sync:1/inner\\.mp3").findAll(html).count())
            assertEquals(1, Regex("/f/inbox/outer\\.mp3").findAll(html).count())
        } finally {
            server.stop()
        }
    }

    @Test
    fun selfCheckDetectsLiveAndStoppedServer() {
        val root = tempRoot()
        writeMedia(root, "a.mp4", 1000)
        val server = MediaServer(roots = { listOf(MediaServer.Root("sync:1", root)) }, token = { "" }, idleMinutes = { 0 })
        server.start(0)
        try {
            assertTrue("running server must pass selfCheck", server.selfCheck())
        } finally {
            server.stop()
        }
        assertTrue("stopped server must fail selfCheck", !server.selfCheck())
    }
}
