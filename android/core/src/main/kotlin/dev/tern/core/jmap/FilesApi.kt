package dev.tern.core.jmap

import dev.tern.core.misc.numberedName
import kotlinx.serialization.json.JsonObject

/*
 * Port of `tern_jmap::files`: file storage (JMAP FileNode, draft-ietf-jmap-filenode as
 * Stalwart v1.2 implements it). Stalwart facts (verified on the desktop): create needs
 * `@type` "Directory"/"File"; names are unique per folder (`alreadyExists` with
 * `existingId`); a non-empty folder needs `onDestroyRemoveChildren`; `FileNode/query`
 * takes no `parentId: null` filter (fetch everything, paged).
 */

private val FILES_USING = listOf(Cap.CORE, Cap.FILENODE)
private const val FILES_PAGE = 200

/** Why a FileNode change failed (the desktop's wording, translated in the UI). */
internal fun fileSetError(e: JsonObject): JmapException.Rejected {
    val kind = e.s("type") ?: "error"
    val description = when (kind) {
        "alreadyExists" -> "a file or folder with that name already exists here"
        "nodeHasChildren" -> "the folder isn't empty"
        else -> e.s("description")
    }
    return JmapException.Rejected(kind, description)
}

/** Does the server offer file storage for this client's account? */
fun JmapClient.supportsFiles(): Boolean = !isShared && session?.has(Cap.FILENODE) == true

/** The largest blob the server accepts in one upload. */
val JmapClient.maxUploadSize: Long get() = session?.maxSizeUpload ?: 50_000_000

/** The account holding the files (the filenode primary account, else the mail account). */
suspend fun JmapClient.filesAccount(): String {
    val s = session ?: connect()
    return s.primary(Cap.FILENODE) ?: s.mailAccountId ?: throw JmapException.Protocol("the session has no files account")
}

/** Every node, paged (`FileNode/query` + `FileNode/get`); the state of the first answer. */
suspend fun JmapClient.allFileNodes(): Pair<List<JsonObject>, String> {
    val account = filesAccount()
    val list = mutableListOf<JsonObject>()
    var state: String? = null
    var position = 0
    while (true) {
        lateinit var q: Call
        lateinit var g: Call
        val r = request(FILES_USING) {
            q = call("FileNode/query", jsonOf("accountId" to account, "position" to position, "limit" to FILES_PAGE))
            g = call("FileNode/get", jsonOf("accountId" to account, "#ids" to q.ref("/ids")))
        }
        // The query first: its error explains a failed back-reference.
        val n = r[q].a("ids")?.size ?: 0
        val got = r[g]
        if (state == null) state = got.s("state") ?: ""
        list += got.a("list").orEmpty().mapNotNull { it.obj() }
        position += n
        if (n < FILES_PAGE) break
    }
    return list to (state ?: "")
}

/** Changed nodes (server JSON) and destroyed ids since [since]. */
data class FileChanges(val changed: List<JsonObject>, val destroyed: List<String>, val newState: String)

/** `FileNode/changes` until done, then the changed nodes. Throws [CannotCalculateChanges]. */
suspend fun JmapClient.fileNodeChanges(since: String): FileChanges {
    val account = filesAccount()
    var state = since
    val changed = LinkedHashSet<String>()
    val destroyed = LinkedHashSet<String>()
    while (true) {
        val r = try {
            call("FileNode/changes", jsonOf("accountId" to account, "sinceState" to state, "maxChanges" to 500), FILES_USING)
        } catch (e: JmapException.Rejected) {
            if (e.type == "cannotCalculateChanges") throw CannotCalculateChanges() else throw e
        }
        for (id in JRaw.strings(r["created"]) + JRaw.strings(r["updated"])) {
            destroyed -= id
            changed += id
        }
        for (id in JRaw.strings(r["destroyed"])) {
            changed -= id
            destroyed += id
        }
        state = r.s("newState") ?: state
        if (r.b("hasMoreChanges") != true) break
    }
    val nodes = mutableListOf<JsonObject>()
    for (chunk in changed.chunked(FILES_PAGE)) {
        val r = call("FileNode/get", jsonOf("accountId" to account, "ids" to chunk), FILES_USING)
        nodes += r.a("list").orEmpty().mapNotNull { it.obj() }
    }
    return FileChanges(nodes, destroyed.toList(), state)
}

/** `FileNode/set`: the response, or the first SetError object. */
private suspend fun JmapClient.fileSetRaw(args: Map<String, Any?>): Result<JsonObject> {
    val r = call("FileNode/set", toJson(mapOf("accountId" to filesAccount()) + args) as JsonObject, FILES_USING)
    JRaw.firstSetError(r)?.let { return Result.failure(SetErrorException(it)) }
    return Result.success(r)
}

private class SetErrorException(val error: JsonObject) : Exception()

private suspend fun JmapClient.fileSet(args: Map<String, Any?>): JsonObject =
    fileSetRaw(args).getOrElse { throw fileSetError((it as SetErrorException).error) }

private fun createdId(r: JsonObject): String =
    r.o("created")?.o("n")?.s("id") ?: throw JmapException.Protocol("the created node has no id")

/** New folder in [parent] (null = top level); returns its id. */
suspend fun JmapClient.createFileFolder(parent: String?, name: String): String =
    createdId(fileSet(mapOf("create" to mapOf("n" to mapOf("@type" to "Directory", "name" to name, "parentId" to parent)))))

/** The folder [name] in [parent], created when missing (`alreadyExists` + `existingId`). */
suspend fun JmapClient.ensureFileFolder(parent: String?, name: String): String {
    val r = fileSetRaw(mapOf("create" to mapOf("n" to mapOf("@type" to "Directory", "name" to name, "parentId" to parent))))
    r.getOrNull()?.let { return createdId(it) }
    val e = (r.exceptionOrNull() as SetErrorException).error
    if (e.s("type") == "alreadyExists") e.s("existingId")?.let { return it }
    throw fileSetError(e)
}

/** New file from a blob of this account (uploaded, or a mail attachment's). Returns its id. */
suspend fun JmapClient.createFile(parent: String?, name: String, blobId: String, mediaType: String): String =
    createdId(fileSet(mapOf("create" to mapOf("n" to fileCreate(parent, name, blobId, mediaType)))))

private fun fileCreate(parent: String?, name: String, blobId: String, mediaType: String) =
    mapOf("@type" to "File", "name" to name, "parentId" to parent, "blobId" to blobId, "mediaType" to mediaType)

/**
 * Like [createFile], but a taken name becomes "name (2).ext", "name (3).ext", …
 * Returns the id and the name used.
 */
suspend fun JmapClient.createFileUnique(parent: String?, name: String, blobId: String, mediaType: String): Pair<String, String> {
    for (n in 1..50) {
        val candidate = if (n == 1) name else numberedName(name, n)
        val r = fileSetRaw(mapOf("create" to mapOf("n" to fileCreate(parent, candidate, blobId, mediaType))))
        r.getOrNull()?.let { return createdId(it) to candidate }
        val e = (r.exceptionOrNull() as SetErrorException).error
        if (e.s("type") != "alreadyExists") throw fileSetError(e)
    }
    throw JmapException.Rejected("alreadyExists", "too many files with that name here")
}

/** Where to move a node: [Top] or into a folder. */
sealed class FileParent {
    data object Top : FileParent()
    data class Folder(val id: String) : FileParent()
}

/** Rename and/or move a node. */
suspend fun JmapClient.updateFileNode(id: String, name: String? = null, parent: FileParent? = null) {
    val patch = buildMap<String, Any?> {
        if (name != null) put("name", name)
        when (parent) {
            null -> {}
            FileParent.Top -> put("parentId", null)
            is FileParent.Folder -> put("parentId", parent.id)
        }
    }
    if (patch.isEmpty()) return
    fileSet(mapOf("update" to mapOf(id to patch)))
}

/** Delete nodes (folders with everything in them when [recursive]; there is no trash). */
suspend fun JmapClient.destroyFileNodes(ids: List<String>, recursive: Boolean = true) {
    fileSet(mapOf("destroy" to ids, "onDestroyRemoveChildren" to recursive))
}

/** One node's server JSON (null: not found). */
suspend fun JmapClient.fileNode(id: String): JsonObject? {
    val r = call("FileNode/get", jsonOf("accountId" to filesAccount(), "ids" to listOf(id)), FILES_USING)
    return r.a("list")?.firstOrNull()?.obj()
}

/**
 * Write a small file: replaces the content of [existing] (or of a file with that name
 * already there), else creates it. Returns the node id. Stalwart replaces content with
 * `FileNode/set update {blobId}`.
 */
suspend fun JmapClient.putFile(parent: String?, name: String, existing: String?, bytes: ByteArray, mediaType: String): String {
    val account = filesAccount()
    val blob = upload(bytes, mediaType, account).blobId
    suspend fun replace(id: String): String { fileSet(mapOf("update" to mapOf(id to mapOf("blobId" to blob)))); return id }
    if (existing != null) {
        try {
            return replace(existing)
        } catch (e: JmapException.Rejected) {
            if (e.type != "notFound") throw e
        }
    }
    val r = fileSetRaw(mapOf("create" to mapOf("n" to fileCreate(parent, name, blob, mediaType))))
    r.getOrNull()?.let { return createdId(it) }
    val e = (r.exceptionOrNull() as SetErrorException).error
    if (e.s("type") == "alreadyExists") e.s("existingId")?.let { return replace(it) }
    throw fileSetError(e)
}
