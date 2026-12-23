package com.x.feature.wechat

import com.x.diagnostics.MemoryPreferences
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class SnsCommentAntiRecallCoreTest {
    private val a = comment(1, "friend", "left")
    private val b = comment(2, "friend", "original")
    private val c = comment(3, "other", "right")

    private fun ledger(preferences: (String) -> android.content.SharedPreferences?) =
            SnsCommentStore(preferences, dispatch = { it() })

    private fun snapshot(vararg nodes: SnsCommentOriginal) =
            SnsCommentAntiRecallCore.Snapshot(nodes.toList(), nodes.size, nodes.size)

    @Test fun allMissingShapesAreHistoryWithoutDeletionEvidence() {
        val archive = listOf(a, b, c)
        val cases = listOf(
                snapshot(b, c) to listOf(a.id),
                snapshot(a, b) to listOf(c.id),
                snapshot(a, c) to listOf(b.id),
                snapshot() to listOf(a.id, b.id, c.id),
                snapshot(a, comment(99, "friend", "new"), c) to listOf(b.id),
                snapshot(a).copy(count = 8, listCount = 5) to listOf(b.id, c.id),
                snapshot(c, a) to listOf(b.id))
        for ((incoming, expected) in cases) {
            assertEquals(expected, SnsCommentAntiRecallCore.visible("self", true,
                    incoming.comments, archive).map { it.id })
        }
        assertEquals(listOf(a.id), SnsCommentAntiRecallCore.visible("self", true,
                emptyList(), listOf(a)).map { it.id })
        assertTrue(SnsCommentAntiRecallCore.visible("self", true, listOf(a), listOf(a)).isEmpty())
        assertTrue(SnsCommentAntiRecallCore.visible("self", true, emptyList(), emptyList()).isEmpty())
    }

    @Test fun ownFakeUnstableAndDuplicateCommentsAreNotArchived() {
        val fake = comment(0x81234567.toInt(), "friend", "fake")
        assertTrue(fake.fake)
        assertEquals(listOf(b.id), SnsCommentAntiRecallCore.originals("self",
                listOf(b, b, fake, b.copy(author = "self"), b.copy(id = ""), b.copy(author = "")))
                .map { it.id })
        assertEquals(listOf(b.id), SnsCommentAntiRecallCore.originals("friend", listOf(b)).map { it.id })
        assertTrue(SnsCommentAntiRecallCore.originals("", listOf(b)).isEmpty())
    }

    @Test fun switchHidesRestoredCommentsWithoutChangingArchive() {
        val archive = listOf(b)
        assertTrue(SnsCommentAntiRecallCore.visible("self", false, listOf(a, c), archive).isEmpty())
        assertEquals(listOf(b), SnsCommentAntiRecallCore.visible("self", true, listOf(a, c), archive))
        assertTrue(SnsCommentAntiRecallCore.visible("self", true, listOf(a, b, c), archive).isEmpty())
        assertEquals(listOf(b), SnsCommentAntiRecallCore.visible("friend", true, listOf(a, c), archive))
        assertEquals("original", b.content)
        assertArrayEquals(comment(2, "friend", "original").bytes, b.bytes)
    }

    @Test fun protocolIdentityUsesStableIdsNotTextAndExcludesOnlyFakeNamespace() {
        val unsigned = comment(0xC1234567.toInt(), "friend", "high bit real")
        assertFalse(unsigned.fake)
        assertEquals("i:3240314215", unsigned.id)
        assertEquals("s:9223372036854775809", comment(5, "friend", "wide", Long.MIN_VALUE + 1).id)
        assertEquals("", comment(0, "friend", "no stable id").id)
        assertNotEquals(b.id, comment(8, "friend", "original").id)
    }

    @Test fun deletedMarkFallsBackTrimsAndKeepsHalfWidthParentheses() {
        assertEquals(" (已删除)", SnsCommentAntiRecallCore.deletedSuffix(null))
        assertEquals(" (已删除)", SnsCommentAntiRecallCore.deletedSuffix(""))
        assertEquals(" (已删除)", SnsCommentAntiRecallCore.deletedSuffix("   "))
        assertEquals(" (已删)", SnsCommentAntiRecallCore.deletedSuffix(" 已删 "))
        assertEquals(" (123456789012)", SnsCommentAntiRecallCore.deletedSuffix("1234567890123"))
    }

    @Test fun malformedProtocolIsIgnored() {
        for (bytes in listOf(byteArrayOf(10, 127), byteArrayOf(0), byteArrayOf(15),
                byteArrayOf(0x80.toByte()), ByteArray(12) { 0xFF.toByte() })) {
            assertNull(SnsCommentAntiRecallCore.decode(bytes))
        }
    }

    @Test fun ledgerArchivesBeforeAnyMissingEventAndKeepsOriginalWhenCommentReturns() {
        val preferences = HashMap<String, MemoryPreferences>()
        val store = ledger { preferences.getOrPut(it) { MemoryPreferences() } }
        assertTrue(store.record("self", "100", listOf(a, b, c)))
        assertEquals(listOf(a.id, b.id, c.id), store.archived("self", "100").map { it.id })
        assertTrue(store.archived("other", "100").isEmpty())
        assertTrue(store.archived("self", "101").isEmpty())
        val prefs = preferences.getValue(SnsCommentStore.namespace("self"))
        val original = prefs.getString("node:100:${b.id}", null)
        val writes = prefs.applyCount
        assertTrue(store.record("self", "100", listOf(a, b, c, b)))
        assertEquals(writes, prefs.applyCount)
        assertTrue(store.record("self", "100", emptyList()))
        assertEquals(listOf(a.id, b.id, c.id), SnsCommentAntiRecallCore.visible("self", true,
                emptyList(), store.archived("self", "100")).map { it.id })
        assertTrue(SnsCommentAntiRecallCore.visible("self", true, listOf(a, b, c),
                store.archived("self", "100")).isEmpty())
        assertEquals(original, prefs.getString("node:100:${b.id}", null))
        val restarted = ledger { preferences[it] }
        assertArrayEquals(b.bytes, restarted.archived("self", "100").single { it.id == b.id }.bytes)
    }

    @Test fun ledgerArchivesOwnAndFriendsButRejectsFakeAndUnknownOwner() {
        val preferences = HashMap<String, MemoryPreferences>()
        val store = ledger { preferences.getOrPut(it) { MemoryPreferences() } }
        assertFalse(store.record("", "100", listOf(b)))
        assertFalse(store.record("self", "", listOf(b)))
        assertTrue(store.record("friend", "100", listOf(b)))
        assertEquals(listOf(b.id), store.archived("friend", "100").map { it.id })
        assertTrue(store.record("self", "100", listOf(b.copy(author = "self"))))
        assertEquals(listOf(b.id), store.archived("self", "100").map { it.id })
        assertTrue(store.record("other", "100", listOf(b.copy(fake = true))))
        assertTrue(store.archived("other", "100").isEmpty())
    }

    @Test fun oldSnapshotThenIncomingKeepsLatestOriginalForSameStableIdAcrossRows() {
        val preferences = MemoryPreferences()
        val store = ledger { preferences }
        val edited = comment(2, "friend", "latest original")
        val oldRows = listOf("100" to listOf(a, b), "101" to listOf(b, c))
        for ((id, old) in oldRows) assertTrue(store.record("self", id, old))
        for ((id, _) in oldRows) assertTrue(store.record("self", id, listOf(edited)))
        for ((id, _) in oldRows) {
            val archived = store.archived("self", id)
            assertEquals(2, archived.size)
            val saved = archived.single { it.id == b.id }
            assertEquals("latest original", saved.content)
            assertArrayEquals(edited.bytes, saved.bytes)
        }
        assertEquals(listOf(a.id), SnsCommentAntiRecallCore.visible("self", true, listOf(edited),
                store.archived("self", "100")).map { it.id })
    }

    @Test fun ledgerKeepsMemoryOnCommitFailureAndRetriesPersistence() {
        val saved = MemoryPreferences()
        var fail = true
        val prefs = object : android.content.SharedPreferences by saved {
            override fun edit(): android.content.SharedPreferences.Editor {
                val editor = saved.edit()
                return object : android.content.SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun putStringSet(key: String?, values: MutableSet<String>?): android.content.SharedPreferences.Editor {
                        editor.putStringSet(key, values)
                        return this
                    }
                    override fun commit(): Boolean = if (fail) false else editor.commit()
                }
            }
        }
        val store = ledger { prefs }
        assertTrue(store.record("self", "100", listOf(b)))
        assertArrayEquals(b.bytes, store.archived("self", "100").single().bytes)
        assertNull(saved.getString("node:100:${b.id}", null))
        fail = false
        assertTrue(store.record("self", "100", listOf(b)))
        assertArrayEquals(b.bytes, store.archived("self", "100").single().bytes)
    }

    @Test fun ledgerDoesNotTouchDatabaseOnCallerAndSurvivesDeleteBeforeFlush() {
        val pending = ArrayList<() -> Unit>()
        val prefs = MemoryPreferences()
        var databaseAccesses = 0
        val store = SnsCommentStore(preferences = { databaseAccesses++; prefs },
                dispatch = { pending.add(it) })
        assertTrue(store.record("self", "100", listOf(a, b)))
        assertEquals(1, pending.size)
        store.markDeleted("self", "100", "2")
        assertTrue(store.record("self", "100", emptyList()))
        assertEquals(listOf(a.id, b.id), store.archived("self", "100").map { it.id })
        assertTrue(store.isDeleted("self", "100", b))
        assertFalse(store.isDeleted("self", "100", a))
        assertEquals(0, databaseAccesses)
        pending.removeAt(0).invoke()
        assertEquals(1, databaseAccesses)
        val restarted = ledger { prefs }
        assertEquals(listOf(a.id, b.id), restarted.archived("self", "100").map { it.id })
        assertTrue(restarted.isDeleted("self", "100", b))
        assertTrue(store.record("self", "100", listOf(comment(2, "friend", "deleted placeholder"))))
        assertEquals("original", store.archived("self", "100").single { it.id == b.id }.content)
    }

    @Test fun backgroundLoadMergesDiskHistoryWithLatestReadWithoutBlockingOrClobbering() {
        val prefs = MemoryPreferences()
        val initial = ledger { prefs }
        initial.record("self", "100", listOf(a, b))
        val pending = ArrayList<() -> Unit>()
        var loaded = 0
        var accesses = 0
        val store = SnsCommentStore(preferences = { accesses++; prefs }, dispatch = { pending.add(it) },
                onLoaded = { loaded++ })
        assertTrue(store.archived("self", "100").isEmpty())
        val edited = comment(2, "friend", "latest read")
        store.record("self", "100", listOf(edited, c))
        assertEquals(listOf(b.id, c.id), store.archived("self", "100").map { it.id })
        assertEquals(0, accesses)
        assertEquals(1, pending.size)
        pending.removeAt(0).invoke()
        assertEquals(1, loaded)
        assertEquals(listOf(a.id, b.id, c.id), store.archived("self", "100").map { it.id })
        assertEquals("latest read", store.archived("self", "100").single { it.id == b.id }.content)
        assertEquals(0, pending.size)
        assertEquals(1, accesses)
    }

    @Test fun loadingNewDeletionEvidenceRefreshesAlreadyCachedOriginalWithoutNewCommentKeys() {
        val prefs = MemoryPreferences()
        val initial = ledger { prefs }
        initial.record("self", "100", listOf(b))
        initial.markDeleted("self", "100", "2")
        val pending = ArrayList<() -> Unit>()
        var refreshed = 0
        val restarted = SnsCommentStore(preferences = { prefs }, dispatch = { pending.add(it) },
                onLoaded = { refreshed++ })
        restarted.record("self", "100", listOf(b))
        assertEquals(listOf(b.id), restarted.archived("self", "100").map { it.id })
        assertFalse(restarted.isDeleted("self", "100", b))
        pending.removeAt(0).invoke()
        assertTrue(restarted.isDeleted("self", "100", b))
        assertEquals(1, refreshed)
        assertEquals(listOf(b.id), restarted.archived("self", "100").map { it.id })
        assertTrue(pending.isEmpty())
    }

    @Test fun backgroundMergeKeepsDeletedDiskOriginalInsteadOfPendingPlaceholderAndPreservesNewReads() {
        for (pendingEvidence in listOf(false, true)) {
            val prefs = MemoryPreferences()
            val initial = ledger { prefs }
            initial.record("self", "100", listOf(b))
            initial.markDeleted("self", "100", "2")
            val pending = ArrayList<() -> Unit>()
            var refreshed = 0
            val restarted = SnsCommentStore(preferences = { prefs }, dispatch = { pending.add(it) },
                    onLoaded = { refreshed++ })
            restarted.record("self", "100", listOf(comment(2, "friend", "deleted placeholder"), c))
            if (pendingEvidence) restarted.markDeleted("self", "100", "2")
            pending.removeAt(0).invoke()
            val archived = restarted.archived("self", "100")
            assertArrayEquals(b.bytes, archived.single { it.id == b.id }.bytes)
            assertArrayEquals(c.bytes, archived.single { it.id == c.id }.bytes)
            assertTrue(restarted.isDeleted("self", "100", b))
            assertEquals(1, refreshed)
            assertTrue(pending.isEmpty())
            assertArrayEquals(b.bytes, ledger { prefs }.archived("self", "100").single { it.id == b.id }.bytes)
        }
    }

    @Test fun deletionOnlyDiskEntryRejectsPendingPlaceholderWithoutInventingReadHistory() {
        for (currentDeletion in listOf(false, true)) {
            val prefs = MemoryPreferences()
            ledger { prefs }.markDeleted("self", "100", "2")
            val pending = ArrayList<() -> Unit>()
            var refreshed = 0
            val restarted = SnsCommentStore(preferences = { prefs }, dispatch = { pending.add(it) },
                    onLoaded = { refreshed++ })
            restarted.record("self", "100", listOf(comment(2, "friend", "deleted placeholder"), c))
            if (currentDeletion) restarted.markDeleted("self", "100", "2")
            pending.removeAt(0).invoke()
            assertEquals(listOf(c.id), restarted.archived("self", "100").map { it.id })
            assertEquals(listOf(c.id), ledger { prefs }.archived("self", "100").map { it.id })
            assertTrue(restarted.isDeleted("self", "100", b))
            assertEquals(1, refreshed)
            assertTrue(pending.isEmpty())
        }
    }

    @Test fun deletionEvidenceCannotCreateNeverReadCommentAndIsAccountAndMomentScoped() {
        val prefs = HashMap<String, MemoryPreferences>()
        val store = ledger { prefs.getOrPut(it) { MemoryPreferences() } }
        store.markDeleted("self", "100", "999")
        assertTrue(store.archived("self", "100").isEmpty())
        assertTrue(SnsCommentAntiRecallCore.visible("self", true, emptyList(),
                store.archived("self", "100")).isEmpty())
        val wide = comment(2, "friend", "wide", Long.MIN_VALUE + 1)
        store.record("self", "100", listOf(wide))
        store.markDeleted("self", "100", "2")
        assertTrue(store.isDeleted("self", "100", wide))
        assertFalse(store.isDeleted("other", "100", wide))
        assertFalse(store.isDeleted("self", "101", wide))
        assertEquals(setOf("2", "9223372036854775809"), wide.serverIds)
        assertArrayEquals(wide.bytes, store.archived("self", "100").single().bytes)
    }

    @Test fun projectionSerializationPreservesHostAddedEditedAndOtherFields() {
        data class Node(var content: String)
        val real = Node("original")
        val deleted = Node("deleted original")
        val addedByHost = Node("host newly added")
        var nodes = mutableListOf(real, deleted)
        var count = 2
        var listCount = 2
        var otherField = "original likes"
        val projection = SnsCommentDisplayProjection({ nodes }, listOf(deleted),
                { count to listCount }, { total, listed -> count = total; listCount = listed })
        real.content = "host edited"
        nodes.add(addedByHost)
        count++
        listCount++
        otherField = "host changed likes"
        val serialized = projection.serialize {
            "${nodes.joinToString { it.content }}|$count|$listCount|$otherField"
        }
        assertEquals("host edited, host newly added|2|2|host changed likes", serialized)
        assertEquals(listOf(real, deleted, addedByHost), nodes)
        assertEquals(3, count)
        assertEquals(3, listCount)
        projection.revoke()
        assertEquals(listOf(real, addedByHost), nodes)
        assertEquals(2, count)
        assertEquals(2, listCount)
        assertEquals("host changed likes", otherField)
        projection.revoke()
        assertEquals(2, count)
    }

    @Test fun projectionRestoresDisplayAfterSerializationFailureAndAcceptsHostListReplacement() {
        val real = Any()
        val archived = Any()
        val sameContentReal = Any()
        var nodes = mutableListOf(real, archived)
        var counts = 2 to 2
        val projection = SnsCommentDisplayProjection({ nodes }, listOf(archived),
                { counts }, { a, b -> counts = a to b })
        nodes = mutableListOf(real, archived, sameContentReal)
        counts = 3 to 3
        val failure = runCatching { projection.serialize {
            assertEquals(listOf(real, sameContentReal), nodes)
            assertEquals(2 to 2, counts)
            error("host serializer failure")
        } }
        assertTrue(failure.isFailure)
        assertEquals(listOf(real, archived, sameContentReal), nodes)
        assertEquals(3 to 3, counts)
        projection.serialize { projection.serialize {
            assertEquals(listOf(real, sameContentReal), nodes)
            assertEquals(2 to 2, counts)
        } }
        assertEquals(3 to 3, counts)
        nodes.remove(archived)
        counts = 2 to 2
        projection.serialize { assertEquals(2 to 2, counts) }
        assertEquals(2 to 2, counts)
    }

    @Test fun projectionKeepsReplacementListAndCountsDuringSerialization() {
        val real = Any()
        val archived = Any()
        val hostAdded = Any()
        var nodes = mutableListOf(real, archived)
        val oldList = nodes
        var counts = 2 to 2
        val projection = SnsCommentDisplayProjection({ nodes }, listOf(archived),
                { counts }, { a, b -> counts = a to b })
        projection.serialize {
            assertEquals(listOf(real), nodes)
            nodes = mutableListOf(real, hostAdded)
            counts = 2 to 2
        }
        assertEquals(listOf(real, hostAdded), nodes)
        assertEquals(listOf(real), oldList)
        assertEquals(2 to 2, counts)
        projection.revoke()
        assertEquals(2 to 2, counts)
    }

    @Test fun projectionRevokedInsideSerializationStaysRevokedAfterSuccessOrFailure() {
        for (fail in listOf(false, true)) {
            val real = Any()
            val archived = Any()
            val nodes = mutableListOf(real, archived)
            var counts = 2 to 2
            val projection = SnsCommentDisplayProjection({ nodes }, listOf(archived),
                    { counts }, { a, b -> counts = a to b })
            val result = runCatching {
                projection.serialize {
                    projection.serialize { projection.revoke() }
                    assertEquals(listOf(real), nodes)
                    if (fail) error("host failure after revoke")
                }
            }
            assertEquals(fail, result.isFailure)
            assertEquals(listOf(real), nodes)
            assertEquals(1 to 1, counts)
            projection.serialize { assertEquals(listOf(real), nodes) }
            projection.revoke()
            assertEquals(1 to 1, counts)
        }
    }

    class HostNode {
        private var bytes = byteArrayOf()
        fun parseFrom(value: ByteArray): HostNode = apply { bytes = value.copyOf() }
        fun toByteArray(): ByteArray = bytes.copyOf()
    }

    class HostObject {
        @JvmField var CommentUserList = java.util.LinkedList<HostNode>()
        @JvmField var CommentCount = 0
        @JvmField var CommentUserListCount = 0
        @JvmField var likes = "host likes"

        fun toByteArray(): ByteArray = SnsCommentAntiRecallFeature.serializeOriginal(this) {
            ByteArrayOutputStream().also { bytes ->
                java.io.DataOutputStream(bytes).use { output ->
                    output.writeInt(CommentCount)
                    output.writeInt(CommentUserListCount)
                    output.writeUTF(likes)
                    output.writeInt(CommentUserList.size)
                    for (node in CommentUserList) {
                        val raw = node.toByteArray()
                        output.writeInt(raw.size)
                        output.write(raw)
                    }
                }
            }.toByteArray()
        }

        fun parseFrom(bytes: ByteArray): HostObject = apply {
            java.io.DataInputStream(bytes.inputStream()).use { input ->
                CommentCount = input.readInt()
                CommentUserListCount = input.readInt()
                likes = input.readUTF()
                CommentUserList.clear()
                repeat(input.readInt()) {
                    val raw = ByteArray(input.readInt())
                    input.readFully(raw)
                    CommentUserList.add(HostNode().parseFrom(raw))
                }
            }
        }
    }

    private fun host(vararg comments: SnsCommentOriginal): HostObject = HostObject().apply {
        CommentUserList.addAll(comments.map { HostNode().parseFrom(it.bytes) })
        CommentCount = comments.size
        CommentUserListCount = comments.size
    }

    private fun display(source: HostObject, archive: List<SnsCommentOriginal>, owner: String = "self"): HostObject =
            SnsCommentAntiRecallFeature.display(owner, "100", source,
                    SnsCommentAntiRecallFeature.snapshot(source), HostObject::class.java,
                    HostNode::class.java, archive, true) as HostObject

    private fun wire(hex: String): SnsCommentOriginal = requireNotNull(SnsCommentAntiRecallCore.decode(
            hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()))

    @Test fun hostWireServerIdIsField12AndReplyTargetField11NeverBecomesIdentity() {
        val first = wire("0a06667269656e6420022a056669727374307b3800586360e907")
        val second = wire("0a06667269656e6420022a067365636f6e64307b3800586360ea07")
        val direct = wire("0a06667269656e6420022a056669727374307b380060eb07")
        assertEquals(listOf("s:1001", "s:1002", "s:1003"), listOf(first.id, second.id, direct.id))
        assertEquals(setOf("1001"), first.serverIds)
        val replyTargetOnly = wire("0a06667269656e6420022a056669727374307b38005863")
        assertEquals("", replyTargetOnly.id)
        assertTrue(SnsCommentAntiRecallCore.originals("self", listOf(replyTargetOnly)).isEmpty())
        val preferences = HashMap<String, MemoryPreferences>()
        val store = ledger { preferences.getOrPut(it) { MemoryPreferences() } }
        val read = host(first, second, direct)
        val raw = read.toByteArray()
        store.record("self", "100", SnsCommentAntiRecallFeature.snapshot(read).comments)
        store.markDeleted("self", "100", "99")
        assertFalse(store.isDeleted("self", "100", first))
        store.markDeleted("self", "100", "1002")
        val archive = ledger { preferences[it] }.archived("self", "100")
        assertEquals(listOf(first.id, second.id, direct.id), archive.map { it.id })
        val incoming = host(direct)
        val projected = display(incoming, archive)
        assertEquals(3, projected.CommentUserList.size)
        for (node in projected.CommentUserList) {
            val comment = SnsCommentAntiRecallCore.decode(node.toByteArray())!!
            val formatted = SnsCommentAntiRecallFeature.restoredComment(node)
            if (comment.id == direct.id) assertNull(formatted)
            else {
                assertEquals("self", formatted?.owner)
                assertEquals("100", formatted?.snsId)
                assertEquals(comment.id, formatted?.comment?.id)
                assertEquals(comment.id == second.id, store.isDeleted("self", "100", formatted!!.comment))
                assertArrayEquals(archive.single { it.id == comment.id }.bytes, node.toByteArray())
            }
        }
        assertArrayEquals(raw, read.toByteArray())
        assertEquals(1, incoming.CommentUserList.size)
        assertEquals(1, HostObject().parseFrom(projected.toByteArray()).CommentUserList.size)
        SnsCommentAntiRecallFeature.revokeProjections()
    }

    @Test fun repeatedDisplayAndShallowHostCopiesKeepFormatterIdentityWithoutDuplicatingHistoryOrCounts() {
        val source = host(a).apply { CommentCount = 8; CommentUserListCount = 4 }
        val sourceBytes = source.toByteArray()
        val archive = listOf(a, b, c)
        var current = display(source, archive)
        val first = current
        repeat(3) {
            val shallow = HostObject().apply {
                CommentUserList.addAll(current.CommentUserList)
                CommentCount = current.CommentCount
                CommentUserListCount = current.CommentUserListCount
                likes = "new host likes"
            }
            val snapshot = SnsCommentAntiRecallFeature.snapshot(shallow)
            assertEquals(listOf(a.id), snapshot.comments.map { it.id })
            assertEquals(8, snapshot.count)
            assertEquals(4, snapshot.listCount)
            current = display(shallow, archive)
            assertEquals(listOf(a.id, b.id, c.id), current.CommentUserList.map {
                SnsCommentAntiRecallCore.decode(it.toByteArray())!!.id
            })
            assertEquals(10, current.CommentCount)
            assertEquals(6, current.CommentUserListCount)
            assertEquals(3, shallow.CommentUserList.size)
            assertEquals(10, shallow.CommentCount)
            assertEquals("new host likes", current.likes)
            for (node in current.CommentUserList.drop(1)) {
                assertNotNull(SnsCommentAntiRecallFeature.restoredComment(node))
            }
            val serialized = HostObject().parseFrom(current.toByteArray())
            assertEquals(1, serialized.CommentUserList.size)
            assertEquals(8, serialized.CommentCount)
            assertEquals(4, serialized.CommentUserListCount)
            assertEquals("new host likes", serialized.likes)
            current = display(current, archive)
        }
        assertArrayEquals(sourceBytes, source.toByteArray())
        SnsCommentAntiRecallFeature.revokeProjections()
        assertEquals(1, first.CommentUserList.size)
        assertEquals(1, current.CommentUserList.size)
        assertEquals(8, current.CommentCount)
    }

    @Test fun asyncArchiveExpansionRebuildsExistingProjectionAndSwitchOrAccountChangeRevokesIt() {
        val source = host(a)
        val first = display(source, listOf(a, b))
        val expanded = display(first, listOf(a, b, c))
        assertEquals(listOf(a.id, b.id, c.id), expanded.CommentUserList.map {
            SnsCommentAntiRecallCore.decode(it.toByteArray())!!.id
        })
        SnsCommentAntiRecallFeature.revokeInactiveProjections("other", true)
        assertEquals(1, first.CommentUserList.size)
        assertEquals(1, expanded.CommentUserList.size)
        val reopened = display(source, listOf(a, b, c))
        assertEquals(3, reopened.CommentUserList.size)
        SnsCommentAntiRecallFeature.revokeInactiveProjections("self", false)
        assertEquals(1, reopened.CommentUserList.size)
        assertEquals(1, reopened.CommentCount)
        assertEquals(1, reopened.CommentUserListCount)
    }

    @Test fun shallowProjectionSerializationStripsOnlyHistoryAndKeepsHostChanges() {
        val projected = display(host(a), listOf(a, b))
        val shallow = HostObject().apply {
            CommentUserList.addAll(projected.CommentUserList)
            CommentUserList.add(HostNode().parseFrom(c.bytes))
            CommentCount = 3
            CommentUserListCount = 3
            likes = "changed by host"
        }
        val wire = HostObject().parseFrom(shallow.toByteArray())
        assertEquals(listOf(a.id, c.id), wire.CommentUserList.map {
            SnsCommentAntiRecallCore.decode(it.toByteArray())!!.id
        })
        assertEquals(2, wire.CommentCount)
        assertEquals("changed by host", wire.likes)
        assertEquals(3, shallow.CommentUserList.size)
        SnsCommentAntiRecallFeature.revokeProjections()
    }

    @Test fun archiveStateSeparatesPendingLoadFromLoadedEmptyAndLoadedHistory() {
        val prefs = MemoryPreferences()
        val pending = ArrayList<() -> Unit>()
        val store = SnsCommentStore({ prefs }, dispatch = { pending.add(it) })
        val loading = store.archive("self", "100")
        assertEquals(SnsCommentStore.LoadState.LOADING, loading.state)
        assertTrue(loading.comments.isEmpty())
        assertEquals(1, pending.size)
        pending.removeAt(0).invoke()
        val empty = store.archive("self", "100")
        assertEquals(SnsCommentStore.LoadState.LOADED_EMPTY, empty.state)
        assertTrue(empty.comments.isEmpty())
        assertTrue(pending.isEmpty())
        store.record("self", "100", listOf(b))
        assertEquals(SnsCommentStore.LoadState.LOADED_NONEMPTY, store.archive("self", "100").state)
        pending.removeAt(0).invoke()
        val restarted = SnsCommentStore({ prefs }, dispatch = { pending.add(it) })
        assertEquals(SnsCommentStore.LoadState.LOADING, restarted.archive("self", "100").state)
        assertTrue(restarted.archive("self", "100").comments.isEmpty())
        pending.removeAt(0).invoke()
        val loaded = restarted.archive("self", "100")
        assertEquals(SnsCommentStore.LoadState.LOADED_NONEMPTY, loaded.state)
        assertArrayEquals(b.bytes, loaded.comments.single().bytes)
        assertTrue(pending.isEmpty())
    }

    @Test fun loadingStateCanContainFreshReadsWithoutPretendingDiskLoadFinished() {
        val pending = ArrayList<() -> Unit>()
        val store = SnsCommentStore({ MemoryPreferences() }, dispatch = { pending.add(it) })
        store.record("self", "100", listOf(b))
        val archive = store.archive("self", "100")
        assertEquals(SnsCommentStore.LoadState.LOADING, archive.state)
        assertArrayEquals(b.bytes, archive.comments.single().bytes)
        assertTrue(store.archive("other", "100").comments.isEmpty())
    }

    @Test fun projectionAndFormatterCountersKeepOriginalAndRestoredEvidenceSeparate() {
        var now = 0L
        var flush: Runnable? = null
        val lines = ArrayList<String>()
        val evidence = SnsCommentDiagnostics({ now }, { task, _ -> flush = task }, {}, { lines.add(it); Unit })
        val source = host(a)
        fun project(archive: List<SnsCommentOriginal>): HostObject = SnsCommentAntiRecallFeature.display(
                "self", "100", source, SnsCommentAntiRecallFeature.snapshot(source),
                HostObject::class.java, HostNode::class.java, archive, true, evidence) as HostObject
        try {
            assertSame(source, project(listOf(a)))
            val projected = project(listOf(a, b, c))
            for (node in projected.CommentUserList) {
                val restored = SnsCommentAntiRecallFeature.restoredComment(node) != null
                evidence.formatterEntered(restored)
                evidence.formatterReturned(restored, true)
            }
            now = 2_000L
            flush!!.run()
            assertEquals(listOf("formatter_original=1 formatter_restored=2 rendered_to_formatter=2 " +
                    "projection_no_missing=1 projection_created=1 restored_nodes=2"), lines)
            assertEquals(1, HostObject().parseFrom(projected.toByteArray()).CommentUserList.size)
            assertEquals(1, source.CommentUserList.size)
        } finally {
            evidence.close()
            SnsCommentAntiRecallFeature.revokeProjections()
        }
    }

    @Test fun archiveCleanupRevokesOnlyHistoryAndRejectsOldDisplaySnapshots() {
        val source = host(a)
        val sourceBytes = source.toByteArray()
        val projected = display(source, listOf(a, b))
        val old = requireNotNull(SnsCommentAntiRecallFeature.restoredComment(projected.CommentUserList.last()))
        val shallow = HostObject().apply {
            CommentUserList.addAll(projected.CommentUserList)
            CommentCount = 2
            CommentUserListCount = 2
        }
        val pending = ArrayList<() -> Unit>()
        assertEquals(1, SnsCommentAntiRecallFeature.clearArchive({ 1 }, { pending.add(it) }))
        assertSame(source, display(source, listOf(a, b)))
        pending.single().invoke()
        assertEquals(1, projected.CommentUserList.size)
        assertEquals(1, projected.CommentCount)
        assertEquals(1, projected.CommentUserListCount)
        assertArrayEquals(sourceBytes, source.toByteArray())
        assertSame(old, SnsCommentAntiRecallFeature.restoredComment(shallow.CommentUserList.last()))
        assertEquals(listOf(a.id), SnsCommentAntiRecallFeature.snapshot(shallow).comments.map { it.id })
        assertSame(source, SnsCommentAntiRecallFeature.display("self", "100", source,
                SnsCommentAntiRecallFeature.snapshot(source), HostObject::class.java,
                HostNode::class.java, listOf(a, b), true, generation = old.generation))
        val fresh = display(source, listOf(a, c))
        assertEquals(2, fresh.CommentUserList.size)
        assertNotEquals(old.generation,
                SnsCommentAntiRecallFeature.restoredComment(fresh.CommentUserList.last())?.generation)
        SnsCommentAntiRecallFeature.revokeProjections()
    }

    @Test fun zeroOriginalCountCleanupStillRevokesHistoryAndAllowsFreshProjection() {
        val source = host(a)
        val sourceBytes = source.toByteArray()
        val projected = display(source, listOf(a, b))
        val old = requireNotNull(SnsCommentAntiRecallFeature.restoredComment(projected.CommentUserList.last()))
        try {
            assertEquals(0, SnsCommentAntiRecallFeature.clearArchive({ 0 }, { it() }))
            assertEquals(1, projected.CommentUserList.size)
            assertEquals(1, projected.CommentCount)
            assertEquals(1, projected.CommentUserListCount)
            assertArrayEquals(sourceBytes, source.toByteArray())
            assertSame(source, SnsCommentAntiRecallFeature.display("self", "100", source,
                    SnsCommentAntiRecallFeature.snapshot(source), HostObject::class.java,
                    HostNode::class.java, listOf(a, b), true, generation = old.generation))
            assertEquals(2, display(source, listOf(a, c)).CommentUserList.size)
        } finally {
            SnsCommentAntiRecallFeature.revokeProjections()
        }
    }

    @Test fun archiveCleanupFailureKeepsExistingDisplayAndAllowsRetry() {
        val source = host(a)
        val projected = display(source, listOf(a, b))
        var dispatched = false
        assertTrue(runCatching {
            SnsCommentAntiRecallFeature.clearArchive({ error("storage unavailable") }, { dispatched = true })
        }.isFailure)
        assertFalse(dispatched)
        assertEquals(2, projected.CommentUserList.size)
        assertEquals(2, display(source, listOf(a, b)).CommentUserList.size)
        SnsCommentAntiRecallFeature.revokeProjections()
    }

    private fun comment(id: Int, author: String, content: String, wide: Long = 0L): SnsCommentOriginal {
        val output = ByteArrayOutputStream()
        fun varint(input: Long) {
            var value = input
            while (value and -128L != 0L) {
                output.write(((value and 127L) or 128L).toInt())
                value = value ushr 7
            }
            output.write(value.toInt())
        }
        fun integer(field: Int, value: Long) { varint(field.toLong() shl 3); varint(value) }
        fun string(field: Int, value: String) {
            val bytes = value.toByteArray()
            varint((field.toLong() shl 3) or 2L); varint(bytes.size.toLong()); output.write(bytes)
        }
        string(1, author)
        integer(4, 2)
        string(5, content)
        integer(6, 123)
        integer(7, id.toLong() and 0xFFFFFFFFL)
        if (wide != 0L) integer(12, wide)
        return requireNotNull(SnsCommentAntiRecallCore.decode(output.toByteArray()))
    }
}
