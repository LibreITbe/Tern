package dev.tern.core.jmap

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FilesApiTest {
    @Test
    fun allNodesArePagedWithTheFirstState() = runBlocking {
        MockJmapExtras().use { m ->
            val ids = (1..200).joinToString(",") { "\"f$it\"" }
            m.reply("""[["FileNode/query", {"ids":[$ids]}, "c0"], ["FileNode/get", {"state":"s1","list":[{"id":"f1","name":"a"}]}, "c1"]]""")
            m.reply("""[["FileNode/query", {"ids":["g"]}, "c0"], ["FileNode/get", {"state":"s2","list":[{"id":"g","name":"b"}]}, "c1"]]""")
            val (list, state) = m.client.allFileNodes()
            assertEquals(listOf("f1", "g"), list.map { it.s("id") })
            assertEquals("s1", state)
            assertEquals(0L, m.args("FileNode/query").l("position"))
            assertEquals(200L, m.args("FileNode/query", 0, m.calls()).l("position"))
        }
    }

    @Test
    fun changesMergeCreatedAndDestroyed() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["FileNode/changes", {"created":["x","y"],"updated":[],"destroyed":[],"newState":"s2","hasMoreChanges":true}, "c0"]]""")
            m.reply("""[["FileNode/changes", {"created":[],"updated":[],"destroyed":["y"],"newState":"s3","hasMoreChanges":false}, "c0"]]""")
            m.reply("""[["FileNode/get", {"list":[{"id":"x","name":"x"}]}, "c0"]]""")
            val ch = m.client.fileNodeChanges("s1")
            assertEquals(listOf("x"), ch.changed.map { it.s("id") })
            assertEquals(listOf("y"), ch.destroyed)
            assertEquals("s3", ch.newState)
        }
    }

    @Test
    fun cannotCalculateChanges() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["error", {"type":"cannotCalculateChanges"}, "c0"]]""")
            assertFailsWith<CannotCalculateChanges> { m.client.fileNodeChanges("old") }
            Unit
        }
    }

    @Test
    fun uniqueNamesAndExistingFolders() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["FileNode/set", {"notCreated":{"n":{"type":"alreadyExists","existingId":"f1"}}}, "c0"]]""")
            m.reply("""[["FileNode/set", {"created":{"n":{"id":"f2"}}}, "c0"]]""")
            assertEquals("f2" to "report (2).pdf", m.client.createFileUnique(null, "report.pdf", "b1", "application/pdf"))
            val first = m.args("FileNode/set").o("create")!!.o("n")!!
            assertEquals(JsonPrimitive("File"), first["@type"])
            assertEquals(JsonNull, first["parentId"])
            assertEquals(JsonPrimitive("report (2).pdf"), m.args("FileNode/set").o("create")!!.o("n")!!["name"])

            m.reply("""[["FileNode/set", {"notCreated":{"n":{"type":"alreadyExists","existingId":"d9"}}}, "c0"]]""")
            assertEquals("d9", m.client.ensureFileFolder("p", ".tern"))

            m.reply("""[["FileNode/set", {"notUpdated":{"f1":{"type":"alreadyExists"}}}, "c0"]]""")
            val e = assertFailsWith<JmapException.Rejected> { m.client.updateFileNode("f1", name = "b") }
            assertEquals("a file or folder with that name already exists here", e.description)
        }
    }

    @Test
    fun moveToTopAndDeleteRecursively() = runBlocking {
        MockJmapExtras().use { m ->
            m.reply("""[["FileNode/set", {"updated":{"f1":null}}, "c0"]]""")
            m.client.updateFileNode("f1", parent = FileParent.Top)
            assertEquals(JsonNull, m.args("FileNode/set").o("update")!!.o("f1")!!["parentId"])
            m.reply("""[["FileNode/set", {"destroyed":["d1"]}, "c0"]]""")
            m.client.destroyFileNodes(listOf("d1"))
            assertEquals(JsonPrimitive(true), m.args("FileNode/set")["onDestroyRemoveChildren"])
        }
    }
}
