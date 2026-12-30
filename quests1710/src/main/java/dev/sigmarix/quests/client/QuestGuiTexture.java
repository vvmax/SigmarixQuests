package dev.sigmarix.quests.client;

import cpw.mods.fml.client.FMLClientHandler;
import cpw.mods.fml.common.FMLLog;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import javax.imageio.ImageIO;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.SimpleTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureUtil;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.resources.data.TextureMetadataSection;
import net.minecraft.util.ResourceLocation;

/**
 * For the quest GUI's own small 2D textures. In 1.7.10 the BufferedImage upload
 * allocates a 4M-int staging array per PNG. A one-level upload uses the same
 * Minecraft pixel path and GL parameters with only the pixels actually present.
 */
final class QuestGuiTexture extends SimpleTexture {
    // Only initialized by bind(), so pure resource selection also works in headless tests.
    private static final class Settings {
        private static final boolean VANILLA = Boolean.getBoolean("sigmarixquests.vanillaGuiTextures")
            || FMLClientHandler.instance().hasOptifine();
    }

    private QuestGuiTexture(ResourceLocation id) {
        super(id);
    }

    static void bind(Minecraft mc, ResourceLocation id) {
        TextureManager manager = mc.getTextureManager();
        if (!Settings.VANILLA && manager.getTexture(id) == null && supported(id)) {
            manager.loadTexture(id, new QuestGuiTexture(id));
        }
        manager.bindTexture(id);
    }

    static boolean supported(ResourceLocation id) {
        String path = id.getResourcePath();
        if ("ftblib".equals(id.getResourceDomain())) {
            return path.equals("textures/gui/background_squares.png") || path.equals("textures/icons/support.png");
        }
        if ("sigmarixquests".equals(id.getResourceDomain())) return path.equals("textures/reference/toasts.png");
        if (!"ftbquests".equals(id.getResourceDomain()) || !path.endsWith(".png")) return false;
        // The animated barrier and task indicator belong to the block atlas.
        if (path.equals("textures/blocks/barrier.png") || path.equals("textures/blocks/screen_front_input.png")) return false;
        return path.startsWith("textures/shapes/") || path.startsWith("textures/gui/")
            || path.startsWith("textures/blocks/") || path.startsWith("textures/items/lootcrate/");
    }

    static boolean small(int width, int height) {
        return width > 0 && height > 0 && width <= 1024 && height <= 1024;
    }

    @Override public void loadTexture(IResourceManager resources) throws IOException {
        deleteGlTexture();
        IResource file = resources.getResource(textureLocation);
        BufferedImage image;
        try (InputStream input = file.getInputStream()) {
            image = ImageIO.read(input);
        }
        if (image == null) throw new IOException("Cannot decode " + textureLocation);
        boolean smooth = false, clamp = false;
        if (file.hasMetadata()) {
            try {
                TextureMetadataSection settings = (TextureMetadataSection)file.getMetadata("texture");
                if (settings != null) {
                    smooth = settings.getTextureBlur();
                    clamp = settings.getTextureClamp();
                }
            } catch (RuntimeException invalid) {
                FMLLog.warning("Ignoring invalid texture metadata for %s", textureLocation);
            }
        }
        int width = image.getWidth(), height = image.getHeight();
        int id = getGlTextureId();
        // Keep high-resolution overrides on the standard chunked path.
        if (!small(width, height)) {
            TextureUtil.uploadTextureImageAllocate(id, image, smooth, clamp);
            return;
        }
        int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
        TextureUtil.allocateTexture(id, width, height);
        TextureUtil.uploadTextureMipmap(new int[][]{pixels}, width, height, 0, 0, smooth, clamp);
    }
}
