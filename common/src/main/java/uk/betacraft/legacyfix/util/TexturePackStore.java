package uk.betacraft.legacyfix.util;

import uk.betacraft.legacyfix.Agent;
import uk.betacraft.legacyfix.Logger;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Runtime side of the texturepack addon: the pack consulted BEFORE the game
 * jar for every resource the patched loader classes request. Lives in common
 * (system classpath) because the game classes are rewritten to call these
 * statics directly - the addon jar is loaded by its own URLClassLoader and is
 * not visible to the game.
 *
 * Pack selection: -Dlf.texturePack=&lt;name&gt;. A bare name resolves as
 * &lt;gameDir&gt;/texturepacks/&lt;name&gt;; a path with separators is used
 * as given. The target may be a zip (a1.2.2 semantics: entries at the zip
 * root mirror the jar-internal paths, e.g. "terrain.png", "mob/char.png") or
 * a directory (loose files under the same relative paths).
 */
public class TexturePackStore {
    private static boolean resolved;
    private static ZipFile pack;
    private static File packDir;

    private static synchronized void resolve() {
        if (resolved) {
            return;
        }
        resolved = true;
        try {
            String name = Agent.getSetting("lf.texturePack");
            if (name == null || name.trim().length() == 0) {
                return;
            }
            name = name.trim();
            File f = new File(name);
            if (!f.isAbsolute()) {
                String gameDir = Agent.getSetting("lf.gameDir");
                File base = gameDir != null
                    ? new File(gameDir, "texturepacks")
                    : new File(System.getProperty("user.home"), "texturepacks");
                f = new File(base, name);
            }
            if (f.isFile() && f.getName().toLowerCase().endsWith(".zip")) {
                pack = new ZipFile(f);
                Logger.info("[texturepack] loaded zip pack: " + f.getAbsolutePath());
            } else if (f.isDirectory()) {
                packDir = f;
                Logger.info("[texturepack] loaded directory pack: " + f.getAbsolutePath());
            } else {
                Logger.error("[texturepack] pack not found: " + f.getAbsolutePath());
            }
        } catch (Throwable t) {
            Logger.error("texturepack resolve", t);
        }
    }

    /**
     * Pack stream for a jar-relative path ("/terrain.png" or "terrain.png"),
     * null when the pack carries no such entry. Only exact-path hits are
     * served - no extension guessing, so non-png resources fall through.
     */
    public static InputStream lf$open(String path) {
        if (path == null) {
            return null;
        }
        resolve();
        if (pack == null && packDir == null) {
            return null;
        }
        String rel = path.startsWith("/") ? path.substring(1) : path;
        try {
            if (pack != null) {
                ZipEntry e = pack.getEntry(rel);
                if (e != null) {
                    return pack.getInputStream(e);
                }
            } else {
                File f = new File(packDir, rel.replace('/', File.separatorChar));
                if (f.isFile()) {
                    return new FileInputStream(f);
                }
            }
        } catch (Throwable t) {
            Logger.error("texturepack open " + path, t);
        }
        return null;
    }

    /** Drop-in for Class.getResourceAsStream: pack first, jar fallback. */
    public static InputStream lf$stream(Class owner, String path) {
        InputStream in = lf$open(path);
        if (in != null) {
            return in;
        }
        return owner == null ? ClassLoader.getSystemResourceAsStream(path) : owner.getResourceAsStream(path);
    }

    /** Drop-in for ClassLoader.getResourceAsStream: pack first, jar fallback. */
    public static InputStream lf$streamLoader(ClassLoader loader, String path) {
        InputStream in = lf$open(path);
        if (in != null) {
            return in;
        }
        return loader == null ? ClassLoader.getSystemResourceAsStream(path) : loader.getResourceAsStream(path);
    }
}
