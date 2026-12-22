package com.corriente.app.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.corriente.data.sync.SyncFolder
import com.corriente.data.sync.SyncFolderUnavailableException

/**
 * Общая папка синхронизации (docs/SYNC_DESIGN.md §3) через SAF-дерево, выбранное пользователем, — обычно папка, которую
 * Syncthing держит одинаковой на всех устройствах. `DocumentsContract` напрямую, как в `SafBackupFolder` (без
 * `androidx.documentfile`). Сети здесь нет (I-24): только локальный `content://`-провайдер.
 *
 * Идентификаторы документов по пути кэшируются на время жизни объекта — движок создаёт новый объект на каждый обмен.
 */
class SafSyncFolder(private val context: Context, private val treeUri: Uri) : SyncFolder {

    private val resolver get() = context.contentResolver
    private val rootId = folderOp { DocumentsContract.getTreeDocumentId(treeUri) }
    private val tree = DocumentTree(rootId, ::children)
    private val ids get() = tree.known

    private fun docUri(id: String) = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)

    /** null — провайдер не ответил. */
    private fun children(parentId: String): List<TreeNode>? {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        return resolver.query(uri, columns, null, null, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    add(TreeNode(c.getString(0), name, isFolder = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR))
                }
            }
        }
    }

    private fun find(path: String): String? = tree.find(path)?.id

    private fun ensureDir(path: String): String {
        find(path)?.let { return it }
        val (parent, name) = split(path)
        val created = DocumentsContract.createDocument(resolver, docUri(ensureDir(parent)), DocumentsContract.Document.MIME_TYPE_DIR, name)
            ?: error("cannot create folder $path")
        return DocumentsContract.getDocumentId(created).also { ids[path] = TreeNode(it, name, isFolder = true) }
    }

    override fun list(dir: String): List<String> = tree.list(dir)

    override fun read(path: String): ByteArray? = folderOp {
        val id = find(path) ?: return@folderOp null
        resolver.openInputStream(docUri(id))?.use { it.readBytes() }
    }

    /**
     * Атомарно: пишем во временный документ и переименовываем. Провайдер без переименования — пишем поверх целевого
     * (недописанный файл движок пропустит до следующего обмена: битый JSON не применяется).
     */
    override fun write(path: String, bytes: ByteArray) = folderOp { writeUnchecked(path, bytes) }

    private fun writeUnchecked(path: String, bytes: ByteArray) {
        val (parent, name) = split(path)
        val dirId = ensureDir(parent)
        val tmpName = ".$name.tmp"
        children(dirId).orEmpty().filter { it.name == tmpName }.forEach { runCatching { DocumentsContract.deleteDocument(resolver, docUri(it.id)) } }
        // octet-stream: провайдер не дописывает расширение по MIME.
        val tmp = DocumentsContract.createDocument(resolver, docUri(dirId), "application/octet-stream", tmpName)
            ?: error("cannot create $path")
        resolver.openOutputStream(tmp, "wt")?.use { it.write(bytes) } ?: error("cannot write $path")

        val existing = find(path)
        if (existing != null) {
            runCatching { DocumentsContract.deleteDocument(resolver, docUri(existing)) }
            ids.remove(path)
        }
        val renamed = runCatching { DocumentsContract.renameDocument(resolver, tmp, name) }.getOrNull()
        if (renamed != null) {
            ids[path] = TreeNode(DocumentsContract.getDocumentId(renamed), name, isFolder = false)
        } else {
            DocumentsContract.deleteDocument(resolver, tmp)
            val target = DocumentsContract.createDocument(resolver, docUri(dirId), "application/octet-stream", name)
                ?: error("cannot create $path")
            resolver.openOutputStream(target, "wt")?.use { it.write(bytes) } ?: error("cannot write $path")
            ids[path] = TreeNode(DocumentsContract.getDocumentId(target), name, isFolder = false)
        }
    }

    override fun delete(path: String) = folderOp {
        val id = find(path) ?: return@folderOp
        runCatching { DocumentsContract.deleteDocument(resolver, docUri(id)) }
        ids.remove(path)
        Unit
    }
}

internal data class TreeNode(val id: String, val name: String, val isFolder: Boolean)

/**
 * Поиск по дереву документов. Нет такой папки или это файл — пустой список; провайдер отказал или не ответил — «папка
 * недоступна»: иначе обмен без доступа к папке выглядел бы успешным.
 */
internal class DocumentTree(rootId: String, private val children: (parentId: String) -> List<TreeNode>?) {
    val known = HashMap<String, TreeNode>().apply { put("", TreeNode(rootId, "", isFolder = true)) }

    fun find(path: String): TreeNode? {
        known[path]?.let { return it }
        val (parent, name) = split(path)
        val folder = find(parent)?.takeIf { it.isFolder } ?: return null
        return childrenOf(folder).firstOrNull { it.name == name }?.also { known[path] = it }
    }

    fun list(dir: String): List<String> = folderOp {
        find(dir)?.takeIf { it.isFolder }?.let { childrenOf(it).map(TreeNode::name) }.orEmpty()
    }

    private fun childrenOf(folder: TreeNode): List<TreeNode> =
        children(folder.id) ?: throw java.io.FileNotFoundException("no answer from the documents provider")
}

private fun split(path: String): Pair<String, String> {
    val i = path.lastIndexOf('/')
    return if (i < 0) "" to path else path.substring(0, i) to path.substring(i + 1)
}

/** W10: любая ошибка провайдера документов при работе с папкой — «папка недоступна» ([SyncFolderUnavailableException]). */
private inline fun <T> folderOp(block: () -> T): T = try {
    block()
} catch (e: SyncFolderUnavailableException) {
    throw e
} catch (e: Exception) {
    throw SyncFolderUnavailableException(e)
}
