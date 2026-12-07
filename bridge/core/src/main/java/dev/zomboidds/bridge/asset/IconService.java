package dev.zomboidds.bridge.asset;

import dev.zomboidds.bridge.Log;
import dev.zomboidds.bridge.port.IconSource;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** Validates icon requests and keeps recently served game icons in memory. */
public final class IconService {

    /** @param permanent whether it's always the same for this game install (mods' icons aren't) */
    public record Icon(byte[] png, boolean permanent) {
    }

    /**
     * A name ({@code Item_Hammer}) or a path of names ({@code Moodles/128/Mood_Sad}); no {@code ..}.
     * Mods name their textures freely, so a name may hold anything but slashes and control characters.
     */
    private static final String NAME = "[^/\\\\\\p{Cntrl}.][^/\\\\\\p{Cntrl}]*";
    private static final Pattern VALID_NAME = Pattern.compile("(?:" + NAME + "/)*" + NAME);
    private static final int MAX_NAME_LENGTH = 128;
    private static final int MAX_CACHED = 512;

    private final IconSource source;
    private final IconSource modSource;
    private final Map<String, Icon> cache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Icon> eldest) {
                    return size() > MAX_CACHED;
                }
            });

    public IconService(IconSource source, IconSource modSource) {
        this.source = source;
        this.modSource = modSource;
    }

    /** Prepares the icon source in the background so the first requests are fast. */
    public void warmUpInBackground() {
        Thread thread = new Thread(() -> {
            long start = System.currentTimeMillis();
            try {
                source.warmUp();
                Log.info("icons ready in " + (System.currentTimeMillis() - start) + " ms");
            } catch (RuntimeException e) {
                Log.error("icon warm-up failed (icons are loaded on demand instead)", e);
            }
        }, "ZomboidDS-icons");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY); // don't compete with the game for CPU
        thread.start();
    }

    public Optional<Icon> find(String name) {
        if (name != null && name.startsWith("_wear/")) {
            return clothing(name);
        }
        return original(name);
    }

    private Optional<Icon> original(String name) {
        if (name == null || name.length() > MAX_NAME_LENGTH || !VALID_NAME.matcher(name).matches()) {
            return Optional.empty();
        }
        Icon cached = cache.get(name);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<Icon> icon = load(source, name).map(png -> new Icon(png, true));
        if (icon.isPresent()) {
            cache.put(name, icon.get());
            return icon;
        }
        // Not remembered, misses neither: the player may still turn the mod on.
        return load(modSource, name).map(png -> new Icon(png, false));
    }

    private static final Pattern RGB = Pattern.compile("[0-9a-f]{6}");

    private Optional<Icon> clothing(String key) {
        if (key.length() > 2 * MAX_NAME_LENGTH + 15) return Optional.empty();
        String[] parts = key.split("/", -1);
        if ((parts.length != 3 && parts.length != 4) || !RGB.matcher(parts[1]).matches()) return Optional.empty();
        Icon cached = cache.get(key);
        if (cached != null) return Optional.of(cached);
        Optional<Icon> base = original(parts[2]);
        if (base.isEmpty()) return base;
        Optional<Icon> layer = parts.length == 4 ? original(parts[3]) : base;
        if (layer.isEmpty()) return base;
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(layer.get().png()));
            if (image == null) return base;
            int rgb = Integer.parseInt(parts[1], 16);
            BufferedImage tinted = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int p = image.getRGB(x, y);
                    int red = ((p >> 16) & 255) * (rgb >> 16) / 255;
                    int green = ((p >> 8) & 255) * ((rgb >> 8) & 255) / 255;
                    int blue = (p & 255) * (rgb & 255) / 255;
                    tinted.setRGB(x, y, (p & 0xff000000) | (red << 16) | (green << 8) | blue);
                }
            }
            if (parts.length == 4) {
                BufferedImage background = ImageIO.read(new ByteArrayInputStream(base.get().png()));
                if (background == null) return base;
                BufferedImage result = new BufferedImage(background.getWidth(), background.getHeight(), BufferedImage.TYPE_INT_ARGB);
                Graphics2D g = result.createGraphics();
                try {
                    g.drawImage(background, 0, 0, null);
                    g.drawImage(tinted, 0, 0, result.getWidth(), result.getHeight(), null);
                } finally {
                    g.dispose();
                }
                tinted = result;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(tinted, "png", out);
            Icon icon = new Icon(out.toByteArray(), base.get().permanent() && layer.get().permanent());
            if (icon.permanent()) cache.put(key, icon);
            return Optional.of(icon);
        } catch (IOException e) {
            Log.warn("could not tint " + parts[2] + ": " + e.getMessage());
            return base;
        }
    }

    private static Optional<byte[]> load(IconSource source, String name) {
        try {
            return source.loadPng(name);
        } catch (RuntimeException e) {
            Log.error("icon source failed for " + name, e);
            return Optional.empty();
        }
    }
}
