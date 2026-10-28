package net.solecraft.headicons;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;
import net.solecraft.headicons.tools.IconPackBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IconPackBuilderTest {
    @TempDir Path directory;

    @Test void generatedPackIsReproducibleAndContainsRenderableTransparentIcons() throws Exception {
        Path source = Path.of(System.getProperty("headicons.packSource"));
        Path first = directory.resolve("first.zip"), second = directory.resolve("second.zip");
        assertEquals(IconPackBuilder.build(source, first), IconPackBuilder.build(source, second));
        assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(second));
        try (ZipFile pack = new ZipFile(first.toFile())) {
            assertEquals(5, pack.size());
            var metadata = JsonParser.parseString(read(pack, "pack.mcmeta")).getAsJsonObject().getAsJsonObject("pack");
            assertEquals(75, metadata.getAsJsonArray("min_format").get(0).getAsInt());
            assertEquals(75, metadata.getAsJsonArray("max_format").get(0).getAsInt());
            var providers = JsonParser.parseString(read(pack, "assets/solecraft/font/head_icons.json"))
                .getAsJsonObject().getAsJsonArray("providers");
            assertEquals(3, providers.size());
            for (int i = 0; i < 3; i++) {
                var font = providers.get(i).getAsJsonObject();
                assertEquals(String.valueOf((char) (0xe000 + i)), font.getAsJsonArray("chars").get(0).getAsString());
                String texture = "assets/solecraft/textures/" + font.get("file").getAsString().split(":", 2)[1];
                try (var input = pack.getInputStream(pack.getEntry(texture))) {
                    var png = ImageIO.read(input);
                    assertEquals(32, png.getWidth()); assertEquals(32, png.getHeight());
                    assertTrue(png.getColorModel().hasAlpha());
                    assertEquals(0, png.getRGB(0, 0) >>> 24);
                    boolean colored = false;
                    for (int y = 0; y < 32; y++) for (int x = 0; x < 32; x++) {
                        if ((png.getRGB(x, y) >>> 24) > 0 && (png.getRGB(x, y) & 0xffffff) != 0) colored = true;
                    }
                    assertTrue(colored);
                }
            }
        }
    }

    @Test void includesUserPngFilesAndPreservesOverridesWithoutJavaChanges() throws Exception {
        Path source = copyMetadata();
        Path textures = source.resolve("assets/solecraft/textures/font"); Files.createDirectories(textures);
        byte[] userImage = {1, 2, 3};
        Files.write(textures.resolve("crown.png"), userImage);
        Files.write(textures.resolve("star.png"), userImage);
        Path output = directory.resolve("custom.zip"); IconPackBuilder.build(source, output);
        try (ZipFile pack = new ZipFile(output.toFile())) {
            for (String icon : List.of("crown", "star")) {
                try (var input = pack.getInputStream(pack.getEntry("assets/solecraft/textures/font/" + icon + ".png"))) {
                    assertArrayEquals(userImage, input.readAllBytes());
                }
            }
        }
    }

    @Test void incompletePackSourcesFailBeforeWritingOutput() throws Exception {
        Path source = copyMetadata();
        Files.delete(source.resolve("assets/solecraft/font/head_icons.json"));
        Path output = directory.resolve("bad.zip");
        assertThrows(IOException.class, () -> IconPackBuilder.build(source, output));
        assertFalse(Files.exists(output));
    }

    private Path copyMetadata() throws IOException {
        Path source = directory.resolve("source"), original = Path.of(System.getProperty("headicons.packSource"));
        for (String file : List.of("pack.mcmeta", "assets/solecraft/font/head_icons.json")) {
            Path target = source.resolve(file); Files.createDirectories(target.getParent());
            Files.copy(original.resolve(file), target);
        }
        return source;
    }

    private static String read(ZipFile pack, String name) throws IOException {
        try (var input = pack.getInputStream(pack.getEntry(name))) { return new String(input.readAllBytes(), StandardCharsets.UTF_8); }
    }
}
