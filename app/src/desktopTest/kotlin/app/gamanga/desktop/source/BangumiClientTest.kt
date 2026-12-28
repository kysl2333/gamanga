package app.gamanga.desktop.source

import kotlin.test.*
import kotlinx.serialization.json.*

class BangumiClientTest {
    @Test fun searchParsesEnvelopeAndRejectsNovelsAndAnimation() {
        val page = BangumiClient.parsePage("""{"total":4,"data":[
            {"id":1,"type":1,"name":"原名","name_cn":"漫画","platform":"漫画","images":{"large":"https://example.test/cover.jpg"},"rating":{"score":8.5,"rank":9,"count":{"10":12}}},
            {"id":2,"type":1,"name":"小说","platform":"小说","tags":[{"name":"漫画"}]},
            {"id":3,"type":2,"name":"动画","platform":"TV"},
            {"id":4,"type":1,"name":"漫画2","book_category":1001}
        ]}""")
        assertEquals(4, page.total)
        assertEquals(listOf(1, 4), page.items.map { it.id })
        assertEquals(9, page.items.first().rank)
        assertEquals(12, page.items.first().votes[10])
    }
    @Test fun parsesInfoboxVariantsAndCollections() {
        val item = BangumiClient.parseItem(Json.parseToJsonElement("""{"id":1,"name":"原名","infobox":[{"key":"作者","value":"某作者"},{"key":"别名","value":[{"v":"名字A"},{"v":"名字B"}]}],"collection":{"wish":12,"doing":34}}""").jsonObject)!!
        assertEquals("原名", item.title)
        assertEquals("名字A、名字B", item.info[1].second)
        assertEquals(34, item.collections["doing"])
    }
    @Test fun absentPlatformIsNotAssumedComic() {
        assertFalse(BangumiClient.isComic(Json.parseToJsonElement("""{"id":1,"type":1,"tags":[{"name":"漫画"}]}""").jsonObject))
    }
    @Test fun searchTitleRemovesVolumeSuffix() {
        assertEquals("作品", BangumiClient.searchTitle("作品 第12卷"))
        assertEquals("作品", BangumiClient.searchTitle("作品 (3)"))
    }
    @Test fun legacyArrayAndPagedRankingBothParse() {
        assertEquals(1, BangumiClient.parseRanking("""[{"id":1,"name":"书"}]""").size)
        assertEquals(1, BangumiClient.parseRanking("""{"data":[{"id":1,"name":"书"}]}""").size)
    }
    @Test fun parseCommentsFiltersBlankAndSupportsTimestampAndAvatarVariants() {
        val page = BangumiClient.parseComments(
            """
            {
              "total": 6,
              "data": [
                {
                  "id": 1001,
                  "comment": "  很喜欢这一卷的节奏  ",
                  "rate": 9,
                  "type": 2,
                  "updatedAt": 1700000000,
                  "user": {
                    "username": "alice",
                    "nickname": "爱丽丝",
                    "avatar": { "medium": "https://lain.bgm.tv/pic/user/m/1.jpg", "small": "https://lain.bgm.tv/pic/user/s/1.jpg" }
                  }
                },
                {
                  "id": 1002,
                  "comment": "   ",
                  "rate": 8,
                  "type": 2,
                  "updatedAt": 1700000001
                },
                {
                  "id": 1003,
                  "comment": "毫秒时间戳与字符串头像",
                  "rate": 7,
                  "type": 3,
                  "updated_at": 1700000123000,
                  "user": {
                    "username": "bob",
                    "nickname": "",
                    "avatar": "https://lain.bgm.tv/pic/user/l/2.jpg"
                  }
                },
                {
                  "id": 1004,
                  "comment": "ISO 时间与回退小图",
                  "updated_at": "2025-05-01T12:30:00Z",
                  "user": {
                    "username": "carol",
                    "avatar": { "medium": "", "small": "https://lain.bgm.tv/pic/user/s/3.jpg" }
                  }
                },
                {
                  "id": 1005,
                  "comment": "缺失用户与异常时间",
                  "updatedAt": "not-a-timestamp"
                },
                {
                  "comment": "缺少 id 应被忽略"
                }
              ]
            }
            """.trimIndent()
        )
        assertEquals(6, page.total)
        assertEquals(listOf(1001L, 1003L, 1004L, 1005L), page.items.map { it.id })

        val first = page.items[0]
        assertEquals("很喜欢这一卷的节奏", first.comment)
        assertEquals("alice", first.username)
        assertEquals("爱丽丝", first.nickname)
        assertEquals("https://lain.bgm.tv/pic/user/m/1.jpg", first.avatar)
        assertEquals(9, first.rate)
        assertEquals(2, first.type)
        assertEquals(1700000000L, first.updatedAt)

        val second = page.items[1]
        assertEquals("bob", second.nickname)
        assertEquals("https://lain.bgm.tv/pic/user/l/2.jpg", second.avatar)
        assertEquals(1700000123L, second.updatedAt)

        val third = page.items[2]
        assertEquals("carol", third.nickname)
        assertEquals("https://lain.bgm.tv/pic/user/s/3.jpg", third.avatar)
        assertEquals(0, third.rate)
        assertEquals(0, third.type)
        assertEquals(1746102600L, third.updatedAt)

        val fourth = page.items[3]
        assertEquals("", fourth.username)
        assertEquals("", fourth.nickname)
        assertNull(fourth.avatar)
        assertEquals(0L, fourth.updatedAt)
        assertEquals(0, fourth.reactionsCount)
    }

    @Test fun parseCommentsSumsReactionUsersAndCountFallbacks() {
        val page = BangumiClient.parseComments(
            """
            {
              "total": 3,
              "data": [
                {
                  "id": 2001,
                  "comment": "多条贴贴统计",
                  "updatedAt": 1700000010,
                  "reactions": [
                    { "value": 1, "users": [{"id": 1}, {"id": 2}] },
                    { "value": 2, "users": [{"id": 3}] }
                  ]
                },
                {
                  "id": 2002,
                  "comment": "按 count 聚合",
                  "updatedAt": 1700000020,
                  "reactions": [
                    { "value": 1, "count": 4 },
                    { "value": 2, "total": 2 }
                  ]
                },
                {
                  "id": 2003,
                  "comment": "数字字段回退",
                  "updatedAt": 1700000030,
                  "reactions": 5
                }
              ]
            }
            """.trimIndent()
        )
        assertEquals(listOf(3, 6, 5), page.items.map { it.reactionsCount })
    }

    @Test fun isSequelOrSpinoffFiltersDerivativesWithoutDroppingOriginalNumberedTitles() {
        fun item(title: String, original: String = "", tags: List<String> = emptyList()) =
            BangumiClient.Item(1, title, null, null, null, original = original, tags = tags)

        assertTrue(BangumiClient.isSequelOrSpinoff(item("某某漫画 第2部")))
        assertTrue(BangumiClient.isSequelOrSpinoff(item("Example Season 2")))
        assertTrue(BangumiClient.isSequelOrSpinoff(item("某作品 外传")))
        assertTrue(BangumiClient.isSequelOrSpinoff(item("某作品", original = "公式ファンブック")))
        assertTrue(BangumiClient.isSequelOrSpinoff(item("某作品", tags = listOf("番外"))))
        assertTrue(BangumiClient.isSequelOrSpinoff(item("某作品 新装版")))

        assertFalse(BangumiClient.isSequelOrSpinoff(item("20世纪少年")))
        assertFalse(BangumiClient.isSequelOrSpinoff(item("3月的狮子")))
        assertFalse(BangumiClient.isSequelOrSpinoff(item("86-不存在的战区-")))
        assertFalse(BangumiClient.isSequelOrSpinoff(item("2nd Life")))
        assertFalse(BangumiClient.isSequelOrSpinoff(item("3rd Avenue")))
        assertTrue(BangumiClient.isSequelOrSpinoff(item("Example 2nd Season")))
        assertFalse(BangumiClient.isSequelOrSpinoff(item("链锯人")))
    }

    @Test fun uaProductSanitizesNonAsciiVersionToRfc9110Token() {
        assertEquals("Gamanga/0.1.0-dev", app.gamanga.desktop.core.AppVersion.formatUaProduct("0.1.0-dev"))
        assertEquals("Gamanga/0.1.0", app.gamanga.desktop.core.AppVersion.formatUaProduct("0.1.0-测试专用版"))
        assertEquals("Gamanga/1.6.1-beta", app.gamanga.desktop.core.AppVersion.formatUaProduct("1.6.1-beta"))
        assertEquals("Gamanga", app.gamanga.desktop.core.AppVersion.formatUaProduct("纯中文版本"))
        assertTrue(app.gamanga.desktop.core.AppVersion.UA_PRODUCT.all { it.code in 0x21..0x7E })
    }

    @Test fun classifyNonOkProbeStatusTreats401And403AsBlockedAnd429WithoutImageOk() {
        assertEquals(MirrorProbe.Blocked, BangumiMirrors.classifyNonOkProbeStatus(403, 50L))
        assertEquals(MirrorProbe.Blocked, BangumiMirrors.classifyNonOkProbeStatus(401, 50L))
        val rateLimited = BangumiMirrors.classifyNonOkProbeStatus(429, 80L)
        assertEquals(MirrorProbe.Ok(80L, imageOk = false), rateLimited)
        assertFalse(rateLimited.isUsable)
        assertEquals(MirrorProbe.Down, BangumiMirrors.classifyNonOkProbeStatus(502, 50L))
    }
}
