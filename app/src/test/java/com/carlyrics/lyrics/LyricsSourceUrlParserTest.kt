package com.carlyrics.lyrics

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * URL 歌词源（ZIP / JSON / JS）字节解析单元测试（无需 JUnit 依赖）
 */
object LyricsSourceUrlParserTest {

    private fun check(condition: Boolean, message: String) {
        if (!condition) {
            throw AssertionError("Test failed: $message")
        }
    }

    private fun testZipBytesExtractsSeparateSources() {
        val js1 = """
            /**
             * @name 测试源A
             * @id test_a
             * @version 1.2.0
             * @author Tester
             * @description 源A描述
             */
            function search() { return []; }
        """.trimIndent()

        val js2 = """
            /**
             * @name 测试源B
             * @id test_b
             * @version 2.0.0
             * @author Tester
             * @description 源B描述
             */
            function search() { return []; }
        """.trimIndent()

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("sources/test_a.js"))
            zos.write(js1.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("sources/test_b.js"))
            zos.write(js2.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        // 即使 URL 无 .zip 后缀，也应通过 PK 魔数识别为 ZIP 并拆分为独立歌词源
        val res = LyricsSourceManager.parseBytesAsSources(
            bytes = baos.toByteArray(),
            sourceUrl = "https://example.com/download?id=123",
            contentType = "application/octet-stream"
        )

        check(res.isSuccess, "ZIP 应解析成功: ${res.exceptionOrNull()}")
        val items = res.getOrThrow()
        check(items.size == 2, "ZIP 应解压出 2 个独立源，实际为 ${items.size}")
        val ids = items.mapNotNull { it.id }.toSet()
        check(ids.contains("test_a") && ids.contains("test_b"), "应包含 test_a 和 test_b，实际为 $ids")
    }

    private fun testJsonCollectionExtractsItems() {
        val json = """
            {
              "name": "测试合集",
              "sources": [
                { "id": "col_1", "name": "合集源1", "version": "1.0.0", "script": "function search(){}" }
              ]
            }
        """.trimIndent()

        val res = LyricsSourceManager.parseBytesAsSources(
            bytes = json.toByteArray(Charsets.UTF_8),
            sourceUrl = "https://example.com/sources.json",
            contentType = "application/json"
        )

        check(res.isSuccess, "JSON 合集应解析成功")
        val items = res.getOrThrow()
        check(items.size == 1 && items[0].id == "col_1", "JSON 合集解析结果不符")
    }

    private fun testSingleJsExtractsSingleSource() {
        val js = """
            /**
             * @name 单源测试
             * @id single_js
             * @version 1.0.1
             */
            function search() { return []; }
        """.trimIndent()

        val res = LyricsSourceManager.parseBytesAsSources(
            bytes = js.toByteArray(Charsets.UTF_8),
            sourceUrl = "https://example.com/single_js.js",
            contentType = "application/javascript"
        )

        check(res.isSuccess, "单源 JS 应解析成功")
        val items = res.getOrThrow()
        check(items.size == 1 && items[0].id == "single_js" && items[0].name == "单源测试", "单源 JS 解析结果不符")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testZipBytesExtractsSeparateSources()
        testJsonCollectionExtractsItems()
        testSingleJsExtractsSingleSource()
        println("LyricsSourceUrlParserTest PASSED (3/3)")
    }
}
