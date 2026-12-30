package dev.sigmarix.quests.client;

import net.minecraft.util.ResourceLocation;
import org.junit.Test;
import static org.junit.Assert.*;

public class QuestGuiTextureTest {
    @Test public void onlyStandaloneQuestTexturesUseTheSmallUpload() {
        for (String id : new String[]{
                "ftbquests:textures/shapes/square/shape.png",
                "ftblib:textures/icons/support.png", "ftblib:textures/gui/background_squares.png",
                "ftbquests:textures/gui/dependency.png", "ftbquests:textures/blocks/screen_side.png",
                "ftbquests:textures/items/lootcrate/top.png", "sigmarixquests:textures/reference/toasts.png"}) {
            assertTrue(id, QuestGuiTexture.supported(new ResourceLocation(id)));
        }
        for (String id : new String[]{
                "ftbquests:textures/blocks/barrier.png", "ftbquests:textures/blocks/screen_front_input.png",
                "ftblib:textures/icons/accept.png", "minecraft:textures/font/ascii.png",
                "other:textures/shapes/square/shape.png", "ftbquests:textures/gui/pin.png.mcmeta",
                "sigmarixquests:remote/slot_1", "sigmarixquests:gui/reference_icons",
                "minecraft:textures/atlas/blocks.png", "ftbquests:textures/tasks/tank.png"}) {
            assertFalse(id, QuestGuiTexture.supported(new ResourceLocation(id)));
        }
    }

    @Test public void highResolutionOverridesKeepTheVanillaChunkedUpload() {
        assertTrue(QuestGuiTexture.small(16, 16));
        assertTrue(QuestGuiTexture.small(1024, 1024));
        assertFalse(QuestGuiTexture.small(0, 256));
        assertFalse(QuestGuiTexture.small(1025, 1));
        assertFalse(QuestGuiTexture.small(1, 2048));
        assertFalse(QuestGuiTexture.small(Integer.MAX_VALUE, Integer.MAX_VALUE));
    }
}
