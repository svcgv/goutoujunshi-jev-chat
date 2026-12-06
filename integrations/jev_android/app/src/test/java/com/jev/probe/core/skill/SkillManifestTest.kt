package com.jev.probe.core.skill

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class SkillManifestTest {
    private val dir = File("src/main/assets/skill")

    @Test fun manifestCoversEveryVerbatimDocumentWithMatchingHash() {
        val manifest = JSONObject(File(dir, "library_manifest.json").readText())
        assertEquals("2026-12-04", manifest.getString("version"))
        val rows = manifest.getJSONArray("files")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val path = SkillCatalog.assetPath(row.getString("path"))
            val bytes = File(dir, path).readBytes()
            assertEquals(row.getLong("bytes"), bytes.size.toLong())
            val digest = sha256(bytes)
            assertEquals(row.getString("sha256"), digest)
            assertEquals(64, digest.length)
        }
    }

    @Test fun checksumFileCanBeVerifiedFromAssetDirectory() {
        val manifest = JSONObject(File(dir, "library_manifest.json").readText())
        val expected = linkedMapOf<String, String>()
        val rows = manifest.getJSONArray("files")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            expected[SkillCatalog.assetPath(row.getString("path"))] = row.getString("sha256")
        }
        val legal = manifest.getJSONArray("legal")
        for (i in 0 until legal.length()) {
            val row = legal.getJSONObject(i)
            expected[row.getString("path")] = row.getString("sha256")
        }

        val sums = File(dir, "SHA256SUMS.txt").readLines().filter { it.isNotBlank() }
        val actual = sums.associate { line ->
            val match = requireNotNull(Regex("([0-9a-f]{64})  (.+)").matchEntire(line)) {
                "invalid checksum line: $line"
            }
            match.groupValues[2] to match.groupValues[1]
        }
        assertEquals(expected.keys, actual.keys)
        for ((path, digest) in actual) {
            val file = File(dir, path)
            assertTrue("checksum file path does not exist: $path", file.isFile)
            assertEquals("manifest mismatch for $path", expected[path], digest)
            assertEquals("checksum mismatch for $path", digest, sha256(file.readBytes()))
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
