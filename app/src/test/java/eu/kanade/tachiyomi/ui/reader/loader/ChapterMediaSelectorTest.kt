package eu.kanade.tachiyomi.ui.reader.loader

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class ChapterMediaSelectorTest {

    private data class FakeEntry(
        val name: String,
        val isFile: Boolean = true,
        val bytes: ByteArray = ByteArray(0),
    )

    @Test
    fun `cbz entries preserve natural order across mixed images and motion videos`() {
        val mp4Header = byteArrayOf(
            0x00,
            0x00,
            0x00,
            0x18,
            'f'.code.toByte(),
            't'.code.toByte(),
            'y'.code.toByte(),
            'p'.code.toByte(),
            'i'.code.toByte(),
            's'.code.toByte(),
            'o'.code.toByte(),
            'm'.code.toByte(),
            0x00,
            0x00,
            0x02,
            0x00,
        )

        val entries = sequenceOf(
            FakeEntry("ComicInfo.xml", isFile = true),
            FakeEntry(".nomedia", isFile = true),
            FakeEntry("chapter1/", isFile = false),
            FakeEntry("10_finale.MP4", isFile = true),
            FakeEntry("2_motion.webm", isFile = true),
            FakeEntry("1_intro.JPG", isFile = true),
            FakeEntry("3_hidden_motion", isFile = true, bytes = mp4Header),
        )

        val selected = ChapterMediaSelector.selectOrdered(
            entries = entries,
            isFile = { it.isFile },
            nameOf = { it.name },
            openStream = { ByteArrayInputStream(it.bytes) },
        )

        selected.map { it.name } shouldContainExactly listOf(
            "1_intro.JPG",
            "2_motion.webm",
            "3_hidden_motion",
            "10_finale.MP4",
        )
        selected.map { it.isVideo } shouldBe listOf(false, true, true, true)
    }
}
