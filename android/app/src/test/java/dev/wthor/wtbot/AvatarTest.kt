package dev.wthor.wtbot

import org.junit.Assert.*
import org.junit.Test

class AvatarTest {
    private val pin = "a".repeat(64)
    private val id = "c".repeat(64)
    private val original = BotProfile("writer", "小舟", "舟", 1, "faux", "faux-1", "", "default")

    @Test fun cropAlwaysStaysInsideAnOrientedImage() {
        assertEquals(CropSquare(200, 0, 400), AvatarCrop().square(800, 400))
        assertEquals(CropSquare(0, 200, 400), AvatarCrop().square(400, 800))
        for ((width, height) in listOf(1 to 1, 1 to 900, 700 to 3, 301 to 301, 300 to 901, 902 to 300)) {
            var crop = AvatarCrop()
            for (step in 0..220) {
                crop = crop.move(width, height, (step % 8).toFloat(), (step % 5 - 2) * .6f, (step % 3 - 1) * .4f)
                val (left, top, side) = crop.square(width, height)
                assertTrue(crop.zoom in 1f..5f)
                assertTrue(side > 0 && left >= 0 && top >= 0)
                assertTrue(left + side <= width && top + side <= height)
            }
        }
    }

    @Test fun cropFollowsPinchAndPanAndClampsAtTheEdges() {
        val zoomed = AvatarCrop().move(800, 400, 2f, focusX = .25f)
        assertEquals(CropSquare(350, 100, 200), zoomed.square(800, 400))
        assertEquals(CropSquare(0, 200, 200), zoomed.move(800, 400, 2f, 4f, -4f).square(800, 400))
    }

    @Test fun aPhotoAndItsTextFallbackAreOneConflictField() {
        val mine = original.copy(avatar = "", avatarId = id)
        val latest = original.copy(avatar = "🍃", version = 2)
        val compared = BotDraft(original, mine).compare(latest)
        assertEquals(setOf(BotField.Avatar), compared.conflicts)
        assertEquals(mine.copy(version = 2), compared.choose(BotField.Avatar, true).value)
        assertEquals(latest, compared.choose(BotField.Avatar, false).value)
        val renamed = BotDraft(original, original.copy(displayName = "新名字")).compare(mine.copy(version = 2))
        assertTrue(renamed.conflicts.isEmpty())
        assertEquals(id, renamed.value.avatarId)
        assertEquals("", renamed.value.avatar)
        val models = listOf(BotModel("faux", "faux-1", listOf("default")))
        assertNull(mine.validationError(models))
        assertNotNull(mine.copy(avatar = "舟").validationError(models))
        assertNotNull(mine.copy(avatarId = "../oops").validationError(models))
    }

    @Test fun catalogPersistsOnlyThumbnailIdentityAndPreservesLegacySettings() {
        val contact = desktopContact(pin, original.botId)
        val workspace = SampleContent.initial().withBotCards(pin, listOf(original.card()))
        val legacy = WorkspaceStorage.encode(workspace).replace("\"avatarId\":null,", "")
            .replace(",\"avatarId\":null", "").replace(",\"showReplyStats\":false", "")
        val old = WorkspaceStorage.decode(legacy)
        assertFalse(old.showReplyStats)
        assertEquals("舟", old[contact].desktop?.avatar)
        val updated = old.withBotCards(pin, listOf(original.copy(avatar = "", avatarId = id, version = 2).card()))
            .copy(showReplyStats = true)
        val snapshot = WorkspaceStorage.encode(updated)
        assertFalse(snapshot.contains("avatarImage"))
        val restored = WorkspaceStorage.decode(snapshot)
        assertEquals(id, restored[contact].desktop?.avatarId)
        assertTrue(restored.showReplyStats)
        assertEquals(workspace["club"], restored["club"])
    }
}
