package net.solecraft.headicons.tools;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;

/** Builds the optional pack from checked-in metadata and original geometric artwork. */
public final class IconPackBuilder {
    private static final int SIZE = 32;
    private static final LocalDateTime ZIP_TIMESTAMP = LocalDateTime.of(1980, 1, 1, 0, 0);
    private static final Color OUTLINE = new Color(0x533224);
    private static final Color GOLD = new Color(0xffd34d);

    private IconPackBuilder() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: IconPackBuilder <resource-pack-directory> <output.zip>");
        }
        Path source = Path.of(args[0]);
        Path output = Path.of(args[1]);
        String sha1 = build(source, output);
        System.out.println("Head-icon resource pack: " + output.toAbsolutePath());
        System.out.println("SHA-1: " + sha1);
    }

    /** The same input and JDK produce identical entry order, timestamps and artwork. */
    public static String build(Path source, Path output) throws IOException {
        Map<String, byte[]> entries = new TreeMap<>();
        Path metadata = source.resolve("pack.mcmeta");
        if (!Files.isRegularFile(metadata, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing regular file: " + metadata);
        }
        entries.put("pack.mcmeta", Files.readAllBytes(metadata));
        Path assets = source.resolve("assets");
        if (!Files.isDirectory(assets, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing assets directory: " + assets);
        }
        // Files.walk does not follow symbolic-link directories. NOFOLLOW_LINKS
        // also prevents copying a symbolic link to an individual asset file.
        try (Stream<Path> paths = Files.walk(assets)) {
            for (Path asset : paths.toList()) {
                if (Files.isRegularFile(asset, LinkOption.NOFOLLOW_LINKS)) {
                    String name = source.relativize(asset).toString().replace('\\', '/');
                    entries.put(name, Files.readAllBytes(asset));
                }
            }
        }
        String font = "assets/solecraft/font/head_icons.json";
        if (!entries.containsKey(font)) {
            throw new IOException("Missing regular file: " + source.resolve(font));
        }
        for (String icon : new String[]{"heart", "star", "smile"}) {
            String texture = "assets/solecraft/textures/font/" + icon + ".png";
            if (!entries.containsKey(texture)) entries.putIfAbsent(texture, drawIcon(icon));
        }

        Path parent = output.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(output))) {
            zip.setLevel(Deflater.BEST_COMPRESSION);
            for (Map.Entry<String, byte[]> contents : entries.entrySet()) {
                ZipEntry entry = new ZipEntry(contents.getKey());
                entry.setTimeLocal(ZIP_TIMESTAMP);
                zip.putNextEntry(entry);
                zip.write(contents.getValue());
                zip.closeEntry();
            }
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(output)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Java must provide SHA-1", impossible);
        }
    }

    private static byte[] drawIcon(String icon) throws IOException {
        BufferedImage image = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
            graphics.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            switch (icon) {
                case "heart" -> drawHeart(graphics);
                case "star" -> drawStar(graphics);
                case "smile" -> drawSmile(graphics);
                default -> throw new IllegalArgumentException("Unknown icon: " + icon);
            }
        } finally {
            graphics.dispose();
        }
        try (ByteArrayOutputStream png = new ByteArrayOutputStream()) {
            if (!ImageIO.write(image, "png", png)) {
                throw new IOException("No PNG writer is available");
            }
            return png.toByteArray();
        }
    }

    private static void drawHeart(Graphics2D graphics) {
        Path2D heart = new Path2D.Double();
        heart.moveTo(16, 28);
        heart.curveTo(13, 25, 3, 17, 3, 10);
        heart.curveTo(3, 2, 12, 1, 16, 8);
        heart.curveTo(20, 1, 29, 2, 29, 10);
        heart.curveTo(29, 17, 19, 25, 16, 28);
        heart.closePath();
        graphics.setColor(new Color(0xff5577));
        graphics.fill(heart);
        graphics.setColor(OUTLINE);
        graphics.draw(heart);
        graphics.setColor(new Color(0xffc2d0));
        graphics.fillOval(7, 6, 5, 3);
    }

    private static void drawStar(Graphics2D graphics) {
        Path2D star = new Path2D.Double();
        for (int point = 0; point < 10; point++) {
            double angle = -Math.PI / 2 + point * Math.PI / 5;
            double radius = point % 2 == 0 ? 14 : 6.3;
            double x = 16 + StrictMath.cos(angle) * radius;
            double y = 16 + StrictMath.sin(angle) * radius;
            if (point == 0) {
                star.moveTo(x, y);
            } else {
                star.lineTo(x, y);
            }
        }
        star.closePath();
        graphics.setColor(GOLD);
        graphics.fill(star);
        graphics.setColor(OUTLINE);
        graphics.draw(star);
    }

    private static void drawSmile(Graphics2D graphics) {
        graphics.setColor(GOLD);
        graphics.fillOval(2, 2, 28, 28);
        graphics.setColor(OUTLINE);
        graphics.drawOval(2, 2, 28, 28);
        graphics.fillOval(9, 10, 3, 5);
        graphics.fillOval(20, 10, 3, 5);
        graphics.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        graphics.drawArc(8, 11, 16, 13, 195, 150);
    }
}
