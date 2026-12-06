package com.jev.probe.evidence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class EvidenceStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private fun store() = EvidenceStore(File(temp.newFolder(), "evidence"))

    private fun source(name: String, text: String) = EvidenceSource(
        name = name,
        declaredBytes = text.toByteArray().size.toLong()
    ) { ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)) }

    private fun resource(name: String): String =
        requireNotNull(javaClass.classLoader?.getResource("chatlab/$name")).readText()

    @Test fun officialJsonAndJsonlSamplesParseAsVersion002() {
        val store = store()
        val privatePreview = store.stage(listOf(source("official-private.json", resource("official-private.json"))))
        val streamPreview = store.stage(listOf(source("official-stream.jsonl", resource("official-stream.jsonl"))))
        assertFalse(privatePreview.fatal)
        assertFalse(streamPreview.fatal)
        assertEquals(2, privatePreview.messageCount)
        assertEquals(3, streamPreview.messageCount)
        assertEquals("private", privatePreview.meta?.type)
        assertEquals("group", streamPreview.meta?.type)
        assertTrue(streamPreview.members.any { it.roles.contains("owner") })
        assertTrue(streamPreview.warningCount == 0)
    }

    @Test fun officialJsonKeepsDifferentMembersWithTheSameNameSeparate() {
        val store = store()
        val preview = store.stage(listOf(source("same.json", PRIVATE_JSON)))
        assertFalse(preview.fatal)
        assertEquals(3, preview.messageCount)
        assertEquals(3, preview.members.size)
        assertEquals(2, preview.members.count { it.accountName == "小王" })
        val session = store.commit(preview.stagedId)
        assertThrows(IllegalArgumentException::class.java) {
            store.summary(session.id, EvidenceRange(session.firstTimestamp, session.lastTimestamp))
        }
        val locked = store.lockMapping(session.id, "self", "a1", true)
        val range = EvidenceRange(locked.firstTimestamp, locked.lastTimestamp)
        assertEquals(2, store.page(locked.id, range).total)
        val summary = store.summary(locked.id, range)
        assertFalse(summary.text.contains("a2"))
    }

    @Test fun lockRequiresExplicitDistinctMemberIds() {
        val store = store()
        val preview = store.stage(listOf(source("same.json", PRIVATE_JSON)))
        val session = store.commit(preview.stagedId)
        assertThrows(IllegalArgumentException::class.java) {
            store.lockMapping(session.id, "self", "a1", false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.lockMapping(session.id, "a1", "a1", true)
        }
        assertNull(store.session(session.id)?.lockedMap)
    }

    @Test fun jsonlMayOmitMembersAndCollectsThemFromSender() {
        val store = store()
        val jsonl = """
            # exported fixture
            {"_type":"header","chatlab":{"version":"0.0.2","exportedAt":1703001600},"meta":{"name":"与小林","platform":"wechat","type":"private"}}
            {"_type":"message","sender":"me-id","accountName":"我","timestamp":1703001600,"type":0,"content":"在吗"}
            {"_type":"message","sender":"other-id","accountName":"小林","timestamp":1703001660,"type":0,"content":"在"}
        """.trimIndent()
        val preview = store.stage(listOf(source("members-omitted.jsonl", jsonl)))
        assertFalse(preview.fatal)
        assertEquals(2, preview.messageCount)
        assertEquals(setOf("me-id", "other-id"), preview.members.map { it.platformId }.toSet())
        assertTrue(preview.members.all { it.inferredFromMessage })
        assertEquals(0, preview.duplicateCount)
    }

    @Test fun duplicatesAreCountedWithinAndAcrossJsonAndJsonlFiles() {
        val store = store()
        val json = """
            {"chatlab":{"version":"0.0.2","exportedAt":1703001600},
             "meta":{"name":"与小林","platform":"wechat","type":"private"},
             "members":[{"platformId":"me","accountName":"我"},{"platformId":"other","accountName":"小林"}],
             "messages":[
               {"platformMessageId":"m1","sender":"other","accountName":"小林","timestamp":1703001000,"type":0,"content":"早上好"},
               {"platformMessageId":"m1","sender":"other","accountName":"小林","timestamp":1703001000,"type":0,"content":"早上好"}
             ]}
        """.trimIndent()
        val jsonl = """
            {"_type":"header","chatlab":{"version":"0.0.2","exportedAt":1703001600},"meta":{"name":"与小林","platform":"wechat","type":"private"}}
            {"_type":"message","platformMessageId":"m1","sender":"other","accountName":"小林","timestamp":1703001000,"type":0,"content":"早上好"}
            {"_type":"message","sender":"me","accountName":"我","timestamp":1703001060,"type":0,"content":"早"}
        """.trimIndent()
        val preview = store.stage(listOf(source("one.json", json), source("two.jsonl", jsonl)))
        assertFalse(preview.fatal)
        assertEquals(2, preview.messageCount)
        assertEquals(2, preview.duplicateCount)
        assertEquals(1, preview.files.first().duplicates)
        assertEquals(1, preview.files.last().duplicates)
    }

    @Test fun privateFilesWithTheSameNameButDifferentMemberIdsAreNotMerged() {
        val store = store()
        val first = PRIVATE_JSON
        val second = """
            {"chatlab":{"version":"0.0.2","exportedAt":1703001600},
             "meta":{"name":"同名私聊","platform":"qq","type":"private"},
             "members":[{"platformId":"self","accountName":"我"},{"platformId":"different-target","accountName":"小王"}],
             "messages":[{"sender":"different-target","accountName":"小王","timestamp":1703001600,"type":0,"content":"另一个人"}]}
        """.trimIndent()
        val preview = store.stage(listOf(source("a.json", first), source("b.json", second)))
        assertTrue(preview.fatal)
        assertTrue(preview.issues.any { it.code == "PRIVATE_MEMBER_MISMATCH" })
        assertFalse(preview.canCommit)
    }

    @Test fun malformedJsonlLineIsCountedSkippedAndDoesNotHideValidRows() {
        val store = store()
        val jsonl = """
            {"_type":"header","chatlab":{"version":"0.0.2","exportedAt":1703001600},"meta":{"name":"坏行","platform":"qq","type":"private"}}
            {"_type":"message","sender":"a","accountName":"我","timestamp":1703001600,"type":0,"content":"一"}
            this is not json
            {"_type":"message","sender":"b","accountName":"对象","timestamp":1703001601,"type":0,"content":"二"}
        """.trimIndent()
        val preview = store.stage(listOf(source("bad.jsonl", jsonl)))
        assertFalse(preview.fatal)
        assertTrue(preview.canCommit)
        assertEquals(2, preview.messageCount)
        assertEquals(1, preview.errorCount)
        assertTrue(preview.issues.any { it.code == "BAD_LINE_JSON" && it.record == 3 })
    }

    @Test fun nonTextAndUnknownPlaceholderTypesRemainCountableAndOpenable() {
        val store = store()
        val json = """
            {"chatlab":{"version":"0.0.2","exportedAt":1703001600},
             "meta":{"name":"异形消息","platform":"qq","type":"private"},
             "members":[{"platformId":"self","accountName":"我"},{"platformId":"target","accountName":"对象"}],
             "messages":[
               {"sender":"self","accountName":"我","timestamp":1703001600,"type":1,"content":null},
               {"sender":"target","accountName":"对象","timestamp":1703001601,"type":20,"content":"恭喜发财"},
               {"sender":"target","accountName":"对象","timestamp":1703001602,"type":99,"content":"自定义卡片"}
             ]}
        """.trimIndent()
        val preview = store.stage(listOf(source("types.json", json)))
        val session = store.commit(preview.stagedId)
        val locked = store.lockMapping(session.id, "self", "target", true)
        val range = EvidenceRange(locked.firstTimestamp, locked.lastTimestamp)
        val page = store.page(locked.id, range, limit = 10)
        assertEquals(listOf("[图片]", "[红包]", "自定义卡片"), page.refs.map { it.preview })
        val redPacket = store.open(locked.id, page.refs[1].citation, range)
        assertNotNull(redPacket)
        assertEquals("恭喜发财", redPacket!!.content)
        assertEquals("[红包]", redPacket.displayText)
    }

    @Test fun fiveTargetInitiationsEnableTrendAndMedianReplyInterval() {
        val store = store()
        val locked = importTrend(store, starts = 5)
        val range = EvidenceRange(locked.firstTimestamp, locked.lastTimestamp)
        val summary = store.summary(locked.id, range)
        assertTrue(summary.stats.trendReady)
        assertTrue(summary.stats.replyReady)
        assertEquals(5, summary.stats.targetInitiations)
        assertEquals(60L, summary.stats.selfReplyMedianSec)
        assertTrue(summary.text.contains("[#"))
        assertTrue(summary.text.contains("不判断爱意"))
    }

    @Test fun fewerThanFiveInitiationsDoNotProduceTrendClaim() {
        val store = store()
        val locked = importTrend(store, starts = 4)
        val summary = store.summary(locked.id, EvidenceRange(locked.firstTimestamp, locked.lastTimestamp))
        assertFalse(summary.stats.trendReady)
        assertTrue(summary.lowSampleNotice?.contains("少于 5 次") == true)
        assertTrue(summary.text.contains("不把少量消息解释为关系变化"))
    }

    @Test fun chapterBoundaryUsesTimeGapAndCitationRange() {
        val store = store()
        val json = privateJson(
            listOf(
                message("self", "我", 1_700_000_000, "一"),
                message("target", "对象", 1_700_000_060, "二"),
                message("target", "对象", 1_700_200_000, "隔天")
            )
        )
        val session = store.lockMapping(store.commit(store.stage(listOf(source("chapter.json", json))).stagedId).id,
            "self", "target", true)
        val chapters = store.chapters(session.id, EvidenceRange(session.firstTimestamp, session.lastTimestamp))
        assertEquals(2, chapters.size)
        assertEquals(1, chapters[0].firstCitation)
        assertEquals(2, chapters[0].lastCitation)
        assertEquals(3, chapters[1].firstCitation)
        assertTrue(chapters[1].reason.contains("24 小时"))
    }

    @Test fun handoffCarriesOnlyTokenAndCannotCiteOutsideLockedRange() {
        val store = store()
        val session = store.lockMapping(store.commit(store.stage(listOf(source("same.json", PRIVATE_JSON))).stagedId).id,
            "self", "a1", true)
        val narrow = EvidenceRange(1_703_001_600, 1_703_001_620)
        val page = store.page(session.id, narrow)
        assertEquals(1, page.total)
        val handoff = store.createHandoff(session.id, narrow, page.refs.map { it.citation })
        assertTrue(handoff.token.length < 80)
        val packageValue = store.openHandoff(handoff.token)
        assertNotNull(packageValue)
        assertEquals(1, packageValue!!.excerpts.size)
        assertNotNull(store.openViaHandoff(session.id, page.refs.first().citation))
        assertNull(store.open(session.id, page.refs.first().citation, EvidenceRange(1_703_001_701, 1_703_001_800)))
        assertThrows(IllegalArgumentException::class.java) {
            store.createHandoff(session.id, narrow, listOf(3))
        }
    }

    @Test fun largeJsonlIsStreamedIndexedPagedAndCanOpenLongOriginal() {
        val store = store()
        val text = buildString {
            appendLine("{\"_type\":\"header\",\"chatlab\":{\"version\":\"0.0.2\",\"exportedAt\":1703001600},\"meta\":{\"name\":\"大记录\",\"platform\":\"qq\",\"type\":\"private\"}}")
            val long = "长".repeat(250_000)
            appendLine("""{"_type":"message","sender":"self","accountName":"我","timestamp":1703000000,"type":0,"content":"$long"}""")
            for (i in 1..10_000) {
                val sender = if (i % 2 == 0) "self" else "target"
                val name = if (sender == "self") "我" else "对象"
                appendLine("{\"_type\":\"message\",\"sender\":\"$sender\",\"accountName\":\"$name\",\"timestamp\":${1_703_000_000L + i},\"type\":0,\"content\":\"消息$i\"}")
            }
        }
        val preview = store.stage(listOf(source("large.jsonl", text)))
        assertFalse(preview.fatal)
        assertEquals(10_001, preview.messageCount)
        val session = store.lockMapping(store.commit(preview.stagedId).id, "self", "target", true)
        val range = EvidenceRange(session.firstTimestamp, session.lastTimestamp)
        val first = store.page(session.id, range, offset = 0, limit = 100)
        val last = store.page(session.id, range, offset = 10_000, limit = 100)
        assertEquals(100, first.refs.size)
        assertEquals(1, last.refs.size)
        assertEquals(250_000, store.open(session.id, 1, range)!!.content!!.length)
        val handoff = store.createHandoff(session.id, range, listOf(1))
        val bounded = store.openHandoff(handoff.token, maxExcerpts = 1, maxCharsPerMessage = 1_000)
        val payload = EvidenceCoachApi.renderTranscript(requireNotNull(bounded), maxTotalChars = 1_200)
        assertTrue(payload.text.contains("[#1]"))
        assertTrue(payload.text.length <= 1_300)
        assertEquals(setOf(1), payload.emittedCitationIds)
    }

    @Test fun staleStagingCanBeCleanedAndCommittedSessionDeleted() {
        val store = store()
        val stale = store.stage(listOf(source("same.json", PRIVATE_JSON)))
        val session = store.commit(store.stage(listOf(source("same2.json", PRIVATE_JSON))).stagedId)
        val staleDir = File(File(storeRoot(store), "staging"), stale.stagedId)
        staleDir.setLastModified(0L)
        assertEquals(1, store.cleanupStaging(maxAgeMillis = 1))
        assertFalse(staleDir.exists())
        assertNotNull(store.session(session.id))
        assertTrue(store.deleteSession(session.id))
        assertNull(store.session(session.id))
    }

    private fun storeRoot(store: EvidenceStore): File {
        val field = EvidenceStore::class.java.getDeclaredField("root")
        field.isAccessible = true
        return field.get(store) as File
    }

    private fun importTrend(store: EvidenceStore, starts: Int): EvidenceSession {
        val messages = ArrayList<String>()
        var time = 1_700_000_000L
        repeat(starts) { index ->
            messages += message("target", "对象", time, "主动$index")
            messages += message("self", "我", time + 60, "回复$index")
            time += 7 * 60 * 60
        }
        val preview = store.stage(listOf(source("trend.json", privateJson(messages))))
        return store.lockMapping(store.commit(preview.stagedId).id, "self", "target", true)
    }

    private fun privateJson(messages: List<String>): String = """
        {"chatlab":{"version":"0.0.2","exportedAt":1703001600},
         "meta":{"name":"同名私聊","platform":"qq","type":"private"},
         "members":[{"platformId":"self","accountName":"我"},{"platformId":"target","accountName":"对象"},{"platformId":"same-name","accountName":"对象"}],
         "messages":[${messages.joinToString(",")}]}
    """.trimIndent()

    private fun message(sender: String, name: String, time: Long, content: String) =
        """{"sender":"$sender","accountName":"$name","timestamp":$time,"type":0,"content":"$content"}"""

    companion object {
        private val PRIVATE_JSON = """
            {"chatlab":{"version":"0.0.2","exportedAt":1703001600},
             "meta":{"name":"同名私聊","platform":"qq","type":"private"},
             "members":[
               {"platformId":"self","accountName":"我"},
               {"platformId":"a1","accountName":"小王"},
               {"platformId":"a2","accountName":"小王"}
             ],
             "messages":[
               {"sender":"self","accountName":"我","timestamp":1703001600,"type":0,"content":"你好 A1"},
               {"sender":"a1","accountName":"小王","timestamp":1703001660,"type":0,"content":"在"},
               {"sender":"a2","accountName":"小王","timestamp":1703002000,"type":0,"content":"别混入 A1"}
             ]}
        """.trimIndent()
    }
}
