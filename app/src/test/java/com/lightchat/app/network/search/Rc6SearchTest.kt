package com.lightchat.app.network.search

import com.lightchat.app.model.SearchMode
import com.lightchat.app.model.SearchException
import org.junit.Assert.*
import org.junit.Test

class Rc6SearchTest {
    @Test fun automaticSearchSkipsRealGreetingsAndPrivateLookupsButKeepsCurrentQuestions() {
        for (text in listOf("额，你好？","嗨～","嗯，谢谢！","Hey, how are you?","你好呀😊","你还记得我的偏好吗？",
            "请查一下我的记忆", "翻译这句新闻", "好无聊，陪我聊聊天", "Tell me a joke", "不要联网，讲个故事")) {
            assertFalse(text, TurnSearchPolicy.offer(SearchMode.AUTO, text))
            assertTrue(TurnSearchPolicy.offer(SearchMode.ON, text))
        }
        for (text in listOf("你好，原神 7.3 卡池是什么？","Python 3.13 release notes","比特币今日价格",
            "联网查一下最新版本，再对照我的记忆", "what about AMD?")) {
            assertTrue(text, TurnSearchPolicy.offer(SearchMode.AUTO, text))
            assertFalse(TurnSearchPolicy.offer(SearchMode.OFF, text))
        }
    }

    @Test fun protectedSearchRejectsPrivateTermsCredentialsAndRefs() {
        val text = "请联网查一下 Python 3.13 的发布时间，对照我的偏好"
        assertTrue(TurnSearchPolicy.permitsQuery("Python \"3.13\" 发布时间",text,true))
        assertFalse(TurnSearchPolicy.permitsQuery("Python apricot",text,true))
        assertEquals("Python 3.13",TurnSearchPolicy.publicQuery("Python 3.13 private-fixture",text,true))
        assertNull(TurnSearchPolicy.publicQuery("apricot",text,true))
        assertNull(TurnSearchPolicy.publicQuery("Python 13912345678",text,true))
        assertFalse(TurnSearchPolicy.permitsQuery("13912345678",text,false))
        assertFalse(TurnSearchPolicy.permitsQuery("abc@example.net",text,false))
        assertFalse(TurnSearchPolicy.permitsQuery("12345678-1234-1234-1234-123456789012",text,false))
        assertFalse(TurnSearchPolicy.permitsQuery("Python",null,true))
        assertFalse(TurnSearchPolicy.permitsQuery("api_key=sk-secret0123456789",text,false))
    }

    private fun row(title: String, host: String, desc: String, more: String = "") =
        "<item><title>"+title+"</title><link>https://"+host+"/story</link><description>"+desc+"</description>"+more+"</item>"
    private fun feed(vararg items: String) =
        "<rss version=\"2.0\" xmlns:content=\"http://purl.org/rss/1.0/modules/content/\"><channel>"+items.joinToString("")+"</channel></rss>"

    @Test fun wrongVersionAndGenericPortalAreNotGroundingEvenWhenTheyComeFirst() {
        val rss=feed(
            row("原神","nav.test","首页 | 注册 | 登录"),
            row("2026 年日历","calendar.test","日本节假日以官方信息为准"),
            row("原字释义","dictionary.test","新华字典 原字的含义"),
            row("原神 17.3 卡池","other.test","原神 17.3 卡池说明"),
            row("原神 7.3 卡池","example.test","", "<content:encoded><![CDATA[<b>原神</b> 7.3 卡池&#x4FE1;息 &amp; 公告]]></content:encoded>"))
        val result=BingRss.parse(rss,"原神 7.3 卡池",1).single()
        assertEquals("https://example.test/story", result.url)
        assertEquals("原神 7.3 卡池信息 & 公告", result.snippet)
    }

    @Test fun siteAndVersionFiltersAndBoundedRefinement() {
        val feed = feed(
            row("Python - Wikipedia","elsewhere.test","Python is a programming language"),
            row("Python 3.13 release notes","unrelated.test","Python 3.13 release notes for this version"),
            row("Python 3.13 release notes","docs.python.org","Public documentation for Python 3.13"))
        assertEquals("https://docs.python.org/story",
            BingRss.parse(feed,"site:python.org Python 3.13 release notes",5).single().url)
        assertTrue(BingRss.parse(feed,"Python 3.14 release notes",5).isEmpty())
        assertEquals("原神 \"7.3\" 卡池",BingRss.refine("原神 7.3 卡池"))
        assertNull(BingRss.refine("原神 \"7.3\" 卡池"))
    }

    @Test fun rejectsMalformedXmlAndNeverFollowsExternalEntities() {
        for (xml in listOf("<html></html>","<rss><item>","<!DOCTYPE rss [<!ENTITY x SYSTEM 'file:///invalid'>]><rss/>")) {
            assertThrows(SearchException::class.java) { BingRss.parse(xml,"test",3) }
        }
        assertTrue(BingRss.parse("<rss><channel/></rss>","test",5).isEmpty())
    }

    @Test fun stripsDuplicateSummariesAndKeepsRelevantShortQuotes() {
        val rss=feed(row("比特币价格","a.test","比特币价格 123 美元"),
            row("最新比特币价格","b.test","比特币价格 123 美元"),
            row("比特币价格","c.test","比特币价格 456 美元"))
        assertEquals(2,BingRss.parse(rss,"比特币价格",5).size)
    }
}
