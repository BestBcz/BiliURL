package com.bcz.bilivideoparser

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqMiniAppCardParserTest {
    private val nav = """{"code":-101,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"}}}"""

    private val reportedMiniAppText = """
        [卡片消息] 小程序
        摘要: [QQ小程序]三个阶段都过的，不是穿越者就是云玩家，而我肯定是后者...《major作业第四期》
        source: 哔哩哔哩
        source_logo: https://open.gtimg.cn/open/app_icon/00/95/17/76/100951776_100_m.png?t=1796867958
        title: 三个阶段都过的，不是穿越者就是云玩家，而我肯定是后者...《major作业第四期》
        preview: https://qq.ugcimg.cn/v1/br4c7p2aqns7ostgadqcov8f7l2soigaaec44h7ppcoif5geg2nv6q7qd6tphfddkp43svm7qsi87vssicd53s7s2ub5vlgmok7cccn7hgvvhhdn7bqdhrphfvmfuhd4/e9vf2tsqr6j29hl2kodb3vahlc
    """.trimIndent()

    @Test
    fun `parses reported QQ official Bilibili mini-app plain text card`() {
        val card = QqMiniAppCardParser.parse(reportedMiniAppText)
        assertNotNull(card)
        assertEquals("小程序", card.cardType)
        assertEquals("哔哩哔哩", card.source)
        assertTrue(QqMiniAppCardParser.isBilibiliCard(card))
        assertEquals(
            "三个阶段都过的，不是穿越者就是云玩家，而我肯定是后者...《major作业第四期》",
            QqMiniAppCardParser.effectiveTitle(card)
        )
    }

    @Test
    fun `falls back to summary when title line is absent and preserves colons inside titles`() {
        val cardText = """
            [卡片消息] 小程序
            摘要: [QQ小程序]CS2: Major 作业第四期：终极版
            source: 哔哩哔哩动画
        """.trimIndent()

        val card = QqMiniAppCardParser.parse(cardText)
        assertNotNull(card)
        assertTrue(QqMiniAppCardParser.isBilibiliCard(card))
        assertEquals("CS2: Major 作业第四期：终极版", QqMiniAppCardParser.effectiveTitle(card))
    }

    @Test
    fun `ignores non-Bilibili cards and Bilibili comics cards`() {
        val weiboCard = QqMiniAppCardParser.parse(
            """
            [卡片消息] 小程序
            摘要: [QQ小程序]某条微博分享
            source: 微博
            title: 某条微博分享
            """.trimIndent()
        )
        assertNotNull(weiboCard)
        assertFalse(QqMiniAppCardParser.isBilibiliCard(weiboCard))

        val comicCard = QqMiniAppCardParser.parse(
            """
            [卡片消息] 小程序
            source: 哔哩哔哩漫画
            title: 某漫画
            """.trimIndent()
        )
        assertNotNull(comicCard)
        assertFalse(QqMiniAppCardParser.isBilibiliCard(comicCard))

        assertNull(QqMiniAppCardParser.parse("普通群聊消息，包含 source: 哔哩哔哩 但不是卡片"))
    }

    @Test
    fun `cleans HTML highlight tags and matches exact, truncated, and rejects unrelated candidates`() {
        val exactTitle = "三个阶段都过的，不是穿越者就是云玩家，而我肯定是后者...《major作业第四期》"
        val candidates = listOf(
            QqMiniAppCardParser.VideoCandidate("BV1111111111", "完全无关的视频标题测试"),
            QqMiniAppCardParser.VideoCandidate(
                "BV1D3Hx6jEhD",
                """<em class="keyword">三个阶段都过的</em>，不是穿越者就是云玩家，而我肯定是后者...《<em class="keyword">major作业第四期</em>》"""
            )
        )
        val matched = QqMiniAppCardParser.selectBestVideoMatch(exactTitle, candidates)
        assertEquals("BV1D3Hx6jEhD", matched?.bvId)

        // Truncated title ending with "..."
        val truncatedTitle = "三个阶段都过的，不是穿越者就是云玩家..."
        val truncatedMatch = QqMiniAppCardParser.selectBestVideoMatch(truncatedTitle, candidates)
        assertEquals("BV1D3Hx6jEhD", truncatedMatch?.bvId)

        // Completely unrelated results must be rejected (no false positive)
        val unrelated = listOf(
            QqMiniAppCardParser.VideoCandidate("BV17x411w7KC", "今天晚饭吃什么教程")
        )
        assertNull(QqMiniAppCardParser.selectBestVideoMatch(exactTitle, unrelated))
    }

    @Test
    fun `BiliApiClient searches video by title via WBI search endpoint and falls back cleanly`() {
        val requests = mutableListOf<String>()
        val client = BiliApiClient(transport = { url ->
            requests.add(url)
            when {
                url.endsWith("/nav") -> nav
                url.contains("/wbi/search/type") ->
                    """{"code":0,"data":{"result":[{"type":"video","bvid":"BV14MCWzTE7E","title":"<em class=\"keyword\">三个阶段都过的</em>，不是穿越者就是云玩家，而我肯定是后者...《major作业第四期》","author":"UP"}]}}"""
                else -> throw IOException("Unexpected URL: $url")
            }
        })

        val bvId = client.searchVideoByTitle("三个阶段都过的，不是穿越者就是云玩家，而我肯定是后者...《major作业第四期》")
        assertEquals("BV14MCWzTE7E", bvId)
        assertTrue(requests.any { it.contains("/x/web-interface/wbi/search/type") && it.contains("w_rid=") })
    }

    @Test
    fun `BiliApiClient falls back to search all v2 when search type fails`() {
        val client = BiliApiClient(transport = { url ->
            when {
                url.endsWith("/nav") -> nav
                url.contains("/search/type") -> throw IOException("HTTP 412")
                url.contains("/wbi/search/all/v2") ->
                    """{"code":0,"data":{"result":[{"result_type":"media_bangumi","data":[]},{"result_type":"video","data":[{"bvid":"BV1QP1bzwEEm","title":"如果这是&amp;复联5的开场"}]}]}}"""
                else -> throw IOException("Unexpected URL: $url")
            }
        })

        val bvId = client.searchVideoByTitle("如果这是&复联5的开场")
        assertEquals("BV1QP1bzwEEm", bvId)
    }
}
