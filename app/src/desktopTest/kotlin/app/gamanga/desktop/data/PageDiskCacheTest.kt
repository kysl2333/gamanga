package app.gamanga.desktop.data

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PageDiskCacheTest {

    private lateinit var tempDir: Path

    @BeforeTest
    fun setup() {
        tempDir = Files.createTempDirectory("gamanga-page-cache-test")
        PageDiskCache.dirOverride = tempDir
        PageDiskCache.setMaxMb(PageDiskCache.DEFAULT_MAX_MB)
    }

    @AfterTest
    fun teardown() {
        PageDiskCache.dirOverride = null
        PageDiskCache.setMaxMb(PageDiskCache.DEFAULT_MAX_MB)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `selectEvictions keeps entries within limit and evicts oldest first`() {
        val entries = listOf(
            DiskCacheEntry("a.img", 40, 100),
            DiskCacheEntry("b.img", 40, 200),
            DiskCacheEntry("c.img", 40, 300),
        )
        assertEquals(emptyList(), selectEvictions(entries, maxBytes = 120))
        // total=120 > max=100 -> target=90, deleting a(40) leaves 80 <= 90
        assertEquals(listOf("a.img"), selectEvictions(entries, maxBytes = 100, targetBytes = 90))
        // max=0 -> evict all
        assertEquals(listOf("a.img", "b.img", "c.img"), selectEvictions(entries, maxBytes = 0))
    }

    @Test
    fun `put and get roundtrip without leaving part files`() {
        val url = "https://example.com/page/001.jpg"
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        PageDiskCache.put(url, payload)

        assertContentEquals(payload, PageDiskCache.get(url))
        val (count, bytes) = PageDiskCache.usage()
        assertEquals(1, count)
        assertEquals(5L, bytes)
        assertTrue(Files.list(tempDir).use { s -> s.noneMatch { it.fileName.toString().endsWith(".part") } })
    }

    @Test
    fun `evicts oldest entries when exceeding maxBytes`() {
        PageDiskCache.setMaxBytes(100L)
        val u1 = "https://example.com/1.jpg"
        val u2 = "https://example.com/2.jpg"
        val u3 = "https://example.com/3.jpg"

        PageDiskCache.put(u1, ByteArray(45) { 1 })
        Files.setLastModifiedTime(tempDir.resolve(PageDiskCache.keyFileName(u1)), FileTime.fromMillis(1000))
        PageDiskCache.put(u2, ByteArray(45) { 2 })
        Files.setLastModifiedTime(tempDir.resolve(PageDiskCache.keyFileName(u2)), FileTime.fromMillis(2000))
        PageDiskCache.put(u3, ByteArray(45) { 3 })

        assertNull(PageDiskCache.get(u1))
        assertContentEquals(ByteArray(45) { 3 }, PageDiskCache.get(u3))
        val (_, totalBytes) = PageDiskCache.usage()
        assertTrue(totalBytes <= 100L)
    }

    @Test
    fun `zero byte file self heals and clearAll respects ownership marker`() {
        val url = "https://example.com/corrupt.jpg"
        PageDiskCache.put(url, byteArrayOf(9, 9))
        val file = tempDir.resolve(PageDiskCache.keyFileName(url))
        Files.write(file, ByteArray(0))
        assertNull(PageDiskCache.get(url))

        PageDiskCache.put(url, byteArrayOf(7, 8, 9))
        val (cleared, freed) = PageDiskCache.clearAll()
        assertEquals(1, cleared)
        assertEquals(3L, freed)
        assertEquals(0 to 0L, PageDiskCache.usage())

        // 缺少归属标记时拒绝清理非受控目录
        val unmarked = Files.createTempDirectory("gamanga-unmarked-cache")
        try {
            val foreign = unmarked.resolve("keep.img")
            Files.writeString(foreign, "important")
            PageDiskCache.dirOverride = unmarked
            val (blockedCount, blockedBytes) = PageDiskCache.clearAll()
            assertEquals(0, blockedCount)
            assertEquals(0L, blockedBytes)
            assertTrue(Files.exists(foreign))
        } finally {
            PageDiskCache.dirOverride = tempDir
            unmarked.toFile().deleteRecursively()
        }
    }
}
