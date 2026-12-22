/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.provider

import android.content.res.AssetFileDescriptor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import org.fcitx.fcitx5.android.R
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * 数据提供者：通过系统「文档」接口（SAF）把应用目录开放给任意文件管理器。
 *
 * ===== 为什么是多个根，而不是一个根 =====
 *
 * 以前这里只有一个根，落在 `getExternalFilesDir(null)`（即 rime 数据所在处）。
 * 于是用户能在文件管理器里看到词库、主题、配置，却**看不到插件目录**——
 * 插件在 `filesDir/plugins/`，属于应用私有内部目录，物理上不在那个根下，
 * 无论怎么点都进不去。
 *
 * 有人会想「那把它挪到 Android/data/... 下面不就平级了」。挪目录要改宿主里
 * 六十多处 `filesDir/plugins/...` 的写法，还要迁移存量数据；而换来的只是路径好看，
 * 能不能看见并不取决于物理位置，取决于**它挂没挂在本 provider 的根上**。
 * rime 之所以可浏览，是因为根恰好落在它那里，不是因为它在 Android/data 里。
 *
 * 所以这里改成多根：一个根一个目录，各自独立成条目，用户从文件管理器里
 * 看到三行——数据（rime）、插件、数据包。加新目录只需在 [roots] 里加一行。
 *
 * ===== 文档 id 的形式 =====
 *
 * 新形态：`<rootId>:<相对路径>`，根自身就是 `<rootId>`。
 * 例如 `plugins:telebox/manifest.json`、`rime:data/rime/default.custom.yaml`。
 *
 * 旧形态：`<root 相对路径>`，没有冒号，基于 external files 目录。
 * 旧形态**必须继续认**——文件管理器与「最近使用」会缓存上次的 URI，
 * 直接失效会让用户看到「找不到文件」，而那是没有解释的失败。
 */
class FcitxDataProvider : DocumentsProvider() {

    companion object {
        /** rime 数据根：external files 目录，与改造前行为一致 */
        const val ROOT_RIME = "rime"

        /** 插件根：每个已安装插件一个子目录 */
        const val ROOT_PLUGINS = "plugins"
        /**
         * 数据包根：`files/datapacks/<插件 id>/<数据包 id>/`
         *
         * 【为什么它必须单独成根，而不是塞进 plugins 根里】物理位置上它确实
         * 不在 `files/plugins/` 下（数据包独立分发、插件升级会整目录替换，
         * 放一起必被删）。而本 provider 能不能看见，只取决于**它挂没挂在
         * 某个根上**，与物理路径好看与否无关——这一点在类注释里已经说过
         * 一次（plugins 根就是这么加进来的）。数据包同理：不给它一个根，
         * 用户在文件管理器里翻遍 plugins 也找不到自己刚装的那包贴纸。
         */
        const val ROOT_DATAPACKS = "datapacks"

        /** 旧版本的根 id（曾用 external files 目录名做 id），仅用于兼容缓存 URI */
        private const val LEGACY_ROOT_ID = "files"

        /** 新形态文档 id 的分隔符；文件名里不会出现它（见 requireSafeName） */
        private const val ID_SEP = ':'

        private const val MIME_TYPE_WILDCARD = "*/*"
        private const val MIME_TYPE_TEXT = "text/plain"
        private const val MIME_TYPE_BIN = "application/octet-stream"

        private val TEXT_EXTENSIONS = arrayOf("conf", "mb", "lua", "yml", "yaml")

        // path relative to rime root that should be recognized as text files
        private val TEXT_FILES = arrayOf(
            "config/config",
            "config/profile",
            "data/punctuation/punc.mb.zh_CN",
            "data/punctuation/punc.mb.zh_HK",
            "data/punctuation/punc.mb.zh_TW"
        )

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_MIME_TYPES,
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE
        )

        private const val SEARCH_RESULTS_LIMIT = 50
    }

    /** 一个根：id 稳定（存进 URI，不可变），dir 是它对应的物理目录 */
    private class RootSpec(val id: String, val dir: File, val title: String)

    /** 顺序即文件管理器里的显示顺序：rime 在前，保持老用户的使用习惯 */
    private val roots = LinkedHashMap<String, RootSpec>()

    /** 旧形态 id 的基准目录（改造前的唯一根） */
    private lateinit var legacyBaseDir: File
    private lateinit var legacyPrefix: File
    private lateinit var textFilePaths: Array<String>

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        val ext = (ctx.getExternalFilesDir(null) ?: ctx.filesDir).canonicalFile
        // 插件根必须存在才能被查询——用户还没装插件时目录可能还没建
        val plugins = File(ctx.filesDir, "plugins").canonicalFile
        if (!plugins.isDirectory && !plugins.mkdirs() && !plugins.isDirectory) {
            // 建不出来就不挂这个根，而不是让它在列表里点进去报错
        } else {
            roots[ROOT_PLUGINS] = RootSpec(
                ROOT_PLUGINS,
                plugins,
                ctx.getString(R.string.provider_root_plugins),
            )
        }
        // 数据包根同理：没装过数据包时目录可能还不存在，建不出来就不挂，
        // 而不是让它在列表里点进去报错。
        val datapacks = File(ctx.filesDir, "datapacks").canonicalFile
        if (datapacks.isDirectory || datapacks.mkdirs() || datapacks.isDirectory) {
            roots[ROOT_DATAPACKS] = RootSpec(
                ROOT_DATAPACKS,
                datapacks,
                ctx.getString(R.string.provider_root_datapacks),
            )
        }
        roots[ROOT_RIME] = RootSpec(ROOT_RIME, ext, ctx.getString(R.string.app_name))
        legacyBaseDir = ext
        legacyPrefix = File(ext.parent ?: "/")
        textFilePaths = Array(TEXT_FILES.size) { ext.resolve(TEXT_FILES[it]).absolutePath }
        return true
    }

    // ===== 文档 id ⇄ 文件 =====

    /** 文件所属的根（按物理路径最长匹配，避免嵌套根抢归属） */
    private fun rootOf(file: File): RootSpec? {
        val p = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        var best: RootSpec? = null
        var bestLen = -1
        for (spec in roots.values) {
            val base = runCatching { spec.dir.canonicalPath }.getOrElse { spec.dir.absolutePath }
            if ((p == base || p.startsWith(base + File.separator)) && base.length > bestLen) {
                best = spec
                bestLen = base.length
            }
        }
        return best
    }

    /** 文件 → 文档 id；不在任何根下时退回旧形态（相对 external files 目录） */
    private fun docIdOf(file: File): String {
        val p = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        val spec = rootOf(file)
        if (spec != null) {
            val base = spec.dir.canonicalPath
            return if (p == base) spec.id else spec.id + ID_SEP + p.removePrefix(base + File.separator)
        }
        val legacyBase = legacyBaseDir.canonicalPath
        return if (p == legacyBase) LEGACY_ROOT_ID else p.removePrefix(legacyPrefix.canonicalPath + File.separator)
    }

    /** 文档 id → 根 id（不含路径）；无法识别返回 null */
    private fun rootIdOf(docId: String): String? {
        val i = docId.indexOf(ID_SEP)
        if (i > 0) {
            val id = docId.substring(0, i)
            if (roots.containsKey(id)) return id
        }
        if (roots.containsKey(docId)) return docId
        if (docId == LEGACY_ROOT_ID) return ROOT_RIME
        return null
    }

    /** Resolve a document id without allowing `..`, absolute paths, or symlinks out of the root. */
    @Throws(FileNotFoundException::class)
    private fun fileFromDocId(docId: String): File {
        val i = docId.indexOf(ID_SEP)
        if (i > 0) {
            val spec = roots[docId.substring(0, i)]
            if (spec != null) {
                val rel = docId.substring(i + 1)
                if (rel.isEmpty()) throw FileNotFoundException("Invalid document id")
                return DocumentPathPolicy.resolve(spec.dir, spec.dir, rel)
            }
        }
        roots[docId]?.let { return it.dir }
        if (docId == LEGACY_ROOT_ID) return roots[ROOT_RIME]!!.dir
        // 旧形态：相对 external files 目录（改造前 docIdPrefix 是它的父目录）
        return DocumentPathPolicy.resolve(legacyBaseDir, legacyPrefix, docId)
    }

    private fun fileWithinAnyRoot(file: File): Boolean = rootOf(file) != null

    private val File.docId: String get() = docIdOf(this)

    // ===== 根查询 =====

    override fun queryRoots(projection: Array<String>?) =
        MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION).apply {
            for (spec in roots.values) {
                newRow().apply {
                    add(Root.COLUMN_ROOT_ID, spec.id)
                    add(
                        Root.COLUMN_FLAGS,
                        Root.FLAG_SUPPORTS_CREATE or Root.FLAG_LOCAL_ONLY or
                            Root.FLAG_SUPPORTS_SEARCH or Root.FLAG_SUPPORTS_IS_CHILD
                    )
                    add(Root.COLUMN_ICON, R.mipmap.app_icon)
                    add(Root.COLUMN_TITLE, spec.title)
                    add(Root.COLUMN_DOCUMENT_ID, spec.id)
                    add(Root.COLUMN_MIME_TYPES, MIME_TYPE_WILDCARD)
                }
            }
        }

    override fun queryDocument(documentId: String, projection: Array<out String>?) =
        MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION).apply {
            newRowFromFile(fileFromDocId(documentId))
        }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<String>?,
        sortOrder: String?
    ) = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION).apply {
        fileFromDocId(parentDocumentId).listFiles()?.sortedBy { it.name.lowercase() }?.forEach {
            newRowFromFile(it)
        }
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor = ParcelFileDescriptor.open(
        fileFromDocId(documentId),
        ParcelFileDescriptor.parseMode(mode)
    )

    @Throws(FileNotFoundException::class)
    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point,
        signal: CancellationSignal?
    ): AssetFileDescriptor {
        val file = fileFromDocId(documentId)
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(pfd, 0, file.length())
    }

    @Throws(FileNotFoundException::class)
    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String
    ): String {
        val newFile = createAbstractFile(parentDocumentId, displayName)
        try {
            val ok = if (mimeType == Document.MIME_TYPE_DIR) {
                newFile.mkdir()
            } else {
                newFile.parentFile?.mkdirs()
                newFile.createNewFile()
            }
            if (!ok) throw FileNotFoundException("createDocument id=${newFile.path} failed")
        } catch (e: IOException) {
            throw FileNotFoundException("createDocument id=${newFile.path} failed: ${e.message}")
        }
        return newFile.docId
    }

    @Throws(FileNotFoundException::class)
    override fun deleteDocument(documentId: String) {
        fileFromDocId(documentId).apply {
            if (roots.values.any { it.dir.canonicalFile == canonicalFile }) {
                throw FileNotFoundException("Cannot delete provider root")
            }
            val root = rootOf(this)?.dir ?: throw FileNotFoundException("Not in any root")
            DocumentPathPolicy.validateTree(root, this)
            val ok = if (isDirectory) deleteRecursively() else delete()
            if (!ok) throw FileNotFoundException("deleteDocument id=$documentId failed")
        }
    }

    override fun getDocumentType(documentId: String): String = fileFromDocId(documentId).mimeType

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        return try {
            val parent = fileFromDocId(parentDocumentId).canonicalFile
            val child = fileFromDocId(documentId).canonicalFile
            child != parent && child.path.startsWith(parent.path + File.separator)
        } catch (_: FileNotFoundException) {
            false
        }
    }

    @Throws(FileNotFoundException::class)
    override fun copyDocument(sourceDocumentId: String, targetParentDocumentId: String): String {
        val oldFile = fileFromDocId(sourceDocumentId)
        val newFile = createAbstractFile(targetParentDocumentId, oldFile.name)
        val srcRoot = rootOf(oldFile) ?: throw FileNotFoundException("Source not in any root")
        // 跨根一律拒绝：两个根对应完全不同的物理目录（外部共享区 vs 应用私有区），
        // 复制过去要么占两份空间，要么把私有数据摊到可被别人读的位置。
        if (rootOf(newFile.parentFile ?: oldFile)?.id != srcRoot.id) {
            throw FileNotFoundException("Cross-root copy is not allowed")
        }
        DocumentPathPolicy.validateTree(srcRoot.dir, oldFile)
        oldFile.apply {
            try {
                val ok = if (isDirectory) {
                    copyRecursively(newFile)
                } else {
                    newFile.parentFile?.mkdirs()
                    copyTo(newFile).exists()
                }
                if (!ok) throw FileNotFoundException("copyDocument id=$sourceDocumentId to ${newFile.docId} failed")
            } catch (e: Exception) {
                throw FileNotFoundException("copyDocument id=$sourceDocumentId to ${newFile.docId} failed: ${e.message}")
            }
        }
        return newFile.docId
    }

    @Throws(FileNotFoundException::class)
    override fun renameDocument(documentId: String, displayName: String): String {
        val oldFile = fileFromDocId(documentId)
        if (roots.values.any { it.dir.canonicalFile == oldFile.canonicalFile }) {
            throw FileNotFoundException("Cannot rename provider root")
        }
        requireSafeName(displayName)
        val newFile = oldFile.resolveSibling(displayName)
        if (newFile.exists() || !fileWithinAnyRoot(newFile)) {
            throw FileNotFoundException("renameDocument id=$documentId to $displayName failed: invalid target")
        }
        if (!oldFile.renameTo(newFile)) {
            throw FileNotFoundException("renameDocument id=$documentId to $displayName failed")
        }
        return newFile.docId
    }

    @Throws(FileNotFoundException::class)
    override fun moveDocument(
        sourceDocumentId: String,
        sourceParentDocumentId: String,
        targetParentDocumentId: String
    ): String {
        val oldFile = fileFromDocId(sourceDocumentId)
        if (roots.values.any { it.dir.canonicalFile == oldFile.canonicalFile }) {
            throw FileNotFoundException("Cannot move provider root")
        }
        val newFile = createAbstractFile(targetParentDocumentId, oldFile.name)
        // 同 copyDocument：跨根搬动等于悄悄改变数据的可见性，不做。
        if (rootIdOf(sourceDocumentId) != rootIdOf(targetParentDocumentId)) {
            throw FileNotFoundException("Cross-root move is not allowed")
        }
        if (!oldFile.renameTo(newFile)) {
            throw FileNotFoundException("moveDocument id=$sourceDocumentId failed")
        }
        return newFile.docId
    }

    @Throws(FileNotFoundException::class)
    override fun querySearchDocuments(
        rootId: String,
        query: String,
        projection: Array<String>?
    ) = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION).apply {
        val q = query.lowercase()
        val rootFile = fileFromDocId(rootId)
        val rootDir = rootOf(rootFile)?.dir ?: rootFile
        rootFile.walkTopDown().onEnter {
            runCatching { DocumentPathPolicy.validate(rootDir, it) }.isSuccess
        }
            .filter { runCatching { DocumentPathPolicy.validate(rootDir, it) }.isSuccess }
            .filter { it.name.lowercase().contains(q) }
            .take(SEARCH_RESULTS_LIMIT)
            .forEach { newRowFromFile(it) }
    }

    private val File.mimeType: String
        get() = when {
            isDirectory -> Document.MIME_TYPE_DIR
            TEXT_EXTENSIONS.contains(extension) -> MIME_TYPE_TEXT
            textFilePaths.contains(absolutePath) -> MIME_TYPE_TEXT
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: MIME_TYPE_BIN
        }

    private fun createAbstractFile(parentDocumentId: String, displayName: String): File {
        requireSafeName(displayName)
        val parent = fileFromDocId(parentDocumentId)
        if (!parent.isDirectory || !fileWithinAnyRoot(parent)) {
            throw FileNotFoundException("Invalid parent document: $parentDocumentId")
        }
        var newFile = parent.resolve(displayName)
        var noConflictId = 2
        while (newFile.exists()) {
            newFile = parent.resolve("$displayName ($noConflictId)")
            noConflictId += 1
        }
        if (!fileWithinAnyRoot(newFile)) {
            throw FileNotFoundException("Invalid document name: $displayName")
        }
        return newFile
    }

    private fun requireSafeName(name: String) {
        // 冒号要挡住：它是新形态文档 id 的分隔符，文件名里出现会让 id 解析错位
        if (name.isEmpty() || name == "." || name == ".." ||
            name.contains('/') || name.contains('\\') || name.contains(ID_SEP)
        ) {
            throw FileNotFoundException("Invalid document name")
        }
    }

    @Throws(FileNotFoundException::class)
    private fun MatrixCursor.newRowFromFile(file: File) {
        if (!file.exists() || !fileWithinAnyRoot(file)) {
            throw FileNotFoundException("File(path=${file.absolutePath}) not found")
        }
        val mimeType = file.mimeType
        var flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) Document.FLAG_SUPPORTS_COPY else 0
        if (file.canWrite()) {
            flags = flags or if (file.isDirectory) {
                Document.FLAG_DIR_SUPPORTS_CREATE
            } else {
                Document.FLAG_SUPPORTS_WRITE
            }
        }
        if (file.parentFile?.canWrite() == true) {
            flags = flags or
                Document.FLAG_SUPPORTS_DELETE or
                Document.FLAG_SUPPORTS_RENAME
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                flags = flags or Document.FLAG_SUPPORTS_MOVE
            }
        }
        if (mimeType.startsWith("image/")) {
            flags = flags or Document.FLAG_SUPPORTS_THUMBNAIL
        }
        newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, file.docId)
            add(Document.COLUMN_MIME_TYPE, mimeType)
            add(Document.COLUMN_DISPLAY_NAME, file.name)
            add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            add(Document.COLUMN_FLAGS, flags)
            add(Document.COLUMN_SIZE, file.length())
        }
    }
}
