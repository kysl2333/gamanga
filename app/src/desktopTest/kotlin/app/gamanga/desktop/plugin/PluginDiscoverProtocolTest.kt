package app.gamanga.desktop.plugin

import app.gamanga.desktop.source.DiscoverSectionLayout
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginDiscoverProtocolTest {

    @Test
    fun veneraExploreCategoryAndRankingProtocolWorksEndToEnd() = runBlocking {
        assertTrue(
            NativePluginBridge.isAvailable(),
            "gamanga_plugin_core.dll must be built and available (err=${NativePluginBridge.lastLoadError()})",
        )
        val script = """
            class VeneraDiscoverSample extends ComicSource {
              name = "Venera Discover Sample";
              key = "venera_discover_sample";
              version = "1.0.0";
              minAppVersion = "1.0.0";
              url = "https://example.com";

              explore = [
                {
                  title: "推荐首页",
                  type: "multiPartPage",
                  load: async (page) => {
                    return [
                      {
                        title: "热门连载",
                        comics: [
                          { id: "c1", title: "作品一", cover: "https://cdn.example.com/1.jpg", subTitle: "第10话" },
                          { id: "c2", title: "非法封面", cover: "file:///C:/Windows/win.ini" }
                        ]
                      }
                    ];
                  }
                },
                {
                  title: "最近更新",
                  type: "multiPageComicList",
                  load: async (page) => {
                    return {
                      comics: [
                        { id: "u" + page, title: "更新第" + page + "页", cover: "https://cdn.example.com/u" + page + ".jpg" }
                      ],
                      maxPage: 3
                    };
                  }
                }
              ];

              category = {
                title: "题材分类",
                parts: [
                  {
                    name: "热门题材",
                    type: "fixed",
                    categories: ["热血", "科幻"],
                    itemType: "category",
                    categoryParams: ["hot", "scifi"]
                  }
                ],
                enableRankingPage: true
              };

              categoryComics = {
                load: async (category, param, options, page) => {
                  return {
                    comics: [
                      { id: "cat_" + param + "_" + page, title: category + ":" + options.join(","), cover: "https://cdn.example.com/cat.jpg" }
                    ],
                    maxPage: 2
                  };
                },
                optionList: [
                  { options: ["all-全部", "done-完结", "popular-today-Popular Today", "popular-week-Popular Week"] }
                ],
                ranking: {
                  options: ["day-日榜", "week-周榜"],
                  load: async (option, page) => {
                    return {
                      comics: [
                        { id: "rank_" + option + "_" + page, title: "排行:" + option, cover: "https://cdn.example.com/rank.jpg" }
                      ],
                      maxPage: 1
                    };
                  }
                }
              };
            }
            new VeneraDiscoverSample();
        """.trimIndent()

        val adapter = JsPluginSourceAdapter.load(
            scriptSource = script,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            kvStore = InMemoryPluginKvStore(),
        )
        try {
            val schema = adapter.discoverSchema
            assertTrue(schema.isAvailable)
            assertEquals(2, schema.tabs.size)
            assertEquals("推荐首页", schema.tabs[0].title)
            assertEquals("最近更新", schema.tabs[1].title)
            assertTrue(schema.tabs[1].supportsPagination)

            val categorySchema = assertNotNull(schema.category)
            assertEquals("题材分类", categorySchema.title)
            assertEquals(1, categorySchema.parts.size)
            assertEquals(listOf("热血", "科幻"), categorySchema.parts[0].categories)
            assertEquals(listOf("hot", "scifi"), categorySchema.parts[0].categoryParams)
            assertEquals(1, categorySchema.optionGroups.size)
            assertEquals(
                listOf("all" to "全部", "done" to "完结", "popular-today" to "Popular Today", "popular-week" to "Popular Week"),
                categorySchema.optionGroups[0].options.map { it.value to it.label },
            )
            assertEquals(2, categorySchema.rankingOptions.size)

            // 1. multiPartPage + REMOTE_HTTP_ONLY 封面清洗
            val partPage = adapter.loadDiscoverTab(schema.tabs[0].id, page = 1)
            assertEquals(1, partPage.sections.size)
            assertEquals("热门连载", partPage.sections[0].title)
            assertEquals(2, partPage.sections[0].comics.size)
            assertEquals("https://cdn.example.com/1.jpg", partPage.sections[0].comics[0].coverUrl)
            assertNull(partPage.sections[0].comics[1].coverUrl)

            // 2. multiPageComicList 分页
            val listPage = adapter.loadDiscoverTab(schema.tabs[1].id, page = 1)
            assertEquals(1, listPage.comics.size)
            assertEquals("u1", listPage.comics[0].sourceId)
            assertTrue(listPage.hasMore)

            // 3. categoryComics 分类筛选
            val catPage = adapter.loadCategoryComics("科幻", "scifi", listOf("done"), page = 1)
            assertEquals(1, catPage.items.size)
            assertEquals("cat_scifi_1", catPage.items[0].sourceId)
            assertEquals("科幻:done", catPage.items[0].title)
            assertTrue(catPage.hasMore)

            // 4. ranking 榜单
            val rankPage = adapter.loadRankingComics("week", page = 1)
            assertEquals(1, rankPage.items.size)
            assertEquals("rank_week_1", rankPage.items[0].sourceId)
            assertFalse(rankPage.hasMore)
        } finally {
            adapter.close()
        }
    }

    @Test
    fun gamangaNativeFlexibleDiscoverProtocolWorksWithoutVeneraExplore() = runBlocking {
        assertTrue(
            NativePluginBridge.isAvailable(),
            "gamanga_plugin_core.dll must be built and available (err=${NativePluginBridge.lastLoadError()})",
        )
        val script = """
            class NativeDiscoverSample extends ComicSource {
              name = "Native Discover Sample";
              key = "native_discover_sample";
              version = "1.0.0";
              minAppVersion = "1.0.0";
              url = "https://example.com";

              discover = {
                tabs: [
                  {
                    id: "curated",
                    title: "编辑精选",
                    filters: [
                      {
                        key: "sort",
                        label: "排序",
                        options: [
                          { value: "hot", label: "最热" },
                          { value: "new", label: "最新" }
                        ]
                      }
                    ],
                    load: async (page, filters, cursor) => {
                      const sortVal = (filters && filters.sort) || "hot";
                      return {
                        sections: [
                          {
                            title: "今日主推 · " + sortVal,
                            layout: "featured",
                            comics: [
                              { id: "hero_1", title: "主打作品", cover: "https://cdn.example.com/hero.jpg", subTitle: "编辑推荐" }
                            ]
                          },
                          {
                            title: "横向画廊",
                            layout: "row",
                            comics: [
                              { id: "h_1", title: "作品A", cover: "https://cdn.example.com/a.jpg" },
                              { id: "h_2", title: "恶意协议", cover: "javascript:alert(1)" }
                            ]
                          }
                        ],
                        hasMore: true,
                        nextCursor: "cursor_page_2"
                      };
                    }
                  }
                ]
              };
            }
            new NativeDiscoverSample();
        """.trimIndent()

        val adapter = JsPluginSourceAdapter.load(
            scriptSource = script,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            kvStore = InMemoryPluginKvStore(),
        )
        try {
            val schema = adapter.discoverSchema
            assertTrue(schema.isAvailable)
            assertEquals(1, schema.tabs.size)
            assertEquals("discover:curated", schema.tabs[0].id)
            assertEquals("编辑精选", schema.tabs[0].title)
            assertEquals(1, schema.tabs[0].filters.size)
            assertEquals("sort", schema.tabs[0].filters[0].key)

            val result = adapter.loadDiscoverTab(
                tabId = schema.tabs[0].id,
                page = 1,
                filters = mapOf("sort" to "new"),
            )
            assertEquals(2, result.sections.size)
            assertEquals("今日主推 · new", result.sections[0].title)
            assertEquals(DiscoverSectionLayout.FEATURED, result.sections[0].layout)
            assertEquals(DiscoverSectionLayout.ROW, result.sections[1].layout)
            assertEquals("https://cdn.example.com/a.jpg", result.sections[1].comics[0].coverUrl)
            assertNull(result.sections[1].comics[1].coverUrl)
            assertTrue(result.hasMore)
            assertEquals("cursor_page_2", result.nextCursor)
        } finally {
            adapter.close()
        }
    }
}
