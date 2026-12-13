package uk.betacraft.legacyfix.addons.texturepack;

import javassist.ClassPool;
import javassist.CtClass;
import javassist.bytecode.ClassFile;
import javassist.bytecode.CodeAttribute;
import javassist.bytecode.CodeIterator;
import javassist.bytecode.ConstPool;
import javassist.bytecode.MethodInfo;
import uk.betacraft.legacyfix.Agent;
import uk.betacraft.legacyfix.Logger;
import uk.betacraft.legacyfix.addon.Addon;
import uk.betacraft.legacyfix.patch.api.CtTransformer;
import uk.betacraft.legacyfix.patch.api.PatchPool;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * texturepack: texture-pack support for the pre-a1.2.2 eras (classic,
 * indev, infdev, alpha 1.0-1.2.0). Those clients load every texture
 * straight from the game jar via Class/ClassLoader.getResourceAsStream
 * inside one small loader class (classic Textures.loadTexture, indev+
 * RenderEngine.getTexture and friends); a1.2.2 added the native
 * TexturePackList mechanism and needs nothing here.
 *
 * Route: structural, no version table. A premain scan of the game jar(s)
 * on java.class.path finds every class whose constant pool references
 * getResourceAsStream(String)InputStream on java.lang.Class or
 * java.lang.ClassLoader, and each site is rewritten IN PLACE:
 * invokevirtual(182) -> invokestatic(184) onto TexturePackStore.lf$stream /
 * lf$streamLoader. Both instructions are 3 bytes and the statics take the
 * receiver as their first argument, so the stack shape is unchanged and no
 * gap is inserted - the pack zip is consulted first, the original jar
 * lookup is the fallback. Non-texture sites (sounds etc.) are harmless:
 * the pack only serves exact-path entries it actually carries.
 *
 * Pack format matches the a1.2.2 semantics: a zip whose root entries mirror
 * the jar-internal paths (terrain.png, mob/char.png, gui/backgrounds.png...),
 * or a directory of loose files. Selection: -Dlf.texturePack=name.zip under
 * &lt;gameDir&gt;/texturepacks/. Opt-in: without the property the addon is
 * fully inert; a jar that already carries TexturePackList (a1.2.2+) also
 * keeps it inert.
 *
 * Author reference (jar inventory cross-checked against the code of each
 * era - only the paths below are ever REQUESTED; everything else in the jar
 * is dead weight a pack file will never reach):
 *
 *   classic (c0.24-c0.30): terrain.png char.png dirt.png rock.png water.png
 *     clouds.png particles.png rain.png default.png gui/gui.png gui/icons.png
 *     item/arrows.png armor/plate.png mob/{creeper,pig,sheep,sheep_fur,
 *     skeleton,spider,zombie}.png
 *     dead in jar: armor/chain.png grass.png item/sign.png 2char.png
 *
 *   indev (in-2010xxxx): classic set + grass.png (far-terrain overlay)
 *     armor/{cloth,chain,gold,iron,diamond}_{1,2}.png (built dynamically from
 *     the armor render index) gui/{container,crafting,furnace,inventory,
 *     items,logo}.png misc/gear.png misc/gearmiddle.png terrain/{sun,moon}.png
 *     art/kz.png shadow.png (requested as "%%/shadow.png" - the prefix is
 *     stripped before the stream call, so the pack entry is the bare path)
 *     mob/spider_eyes.png
 *     dead in jar: rock.png rain.png item/sign.png 2char.png
 *
 *   infdev/alpha (inf-* .. a1.2.0): indev set + rain.png item/sign.png
 *     item/cart.png mob/saddle.png misc/vignette.png
 *     dead in jar: rock.png grass.png waterterrain.png fluff.png
 *     item/door.png 2char.png
 *
 * pack.txt/pack.png carry no meaning before a1.2.2 (no picker GUI ever
 * reads them); they are harmless extras in a pack aimed at our hook.
 * A pack may ship the union of all eras' paths - every version only
 * requests the files it knows.
 */
public class TexturePackAddon extends Addon {

    private static final String STORE = "uk/betacraft/legacyfix/util/TexturePackStore";
    private static final String RES_DESC = "(Ljava/lang/String;)Ljava/io/InputStream;";

    public void patch(PatchPool pool) throws Exception {
        String name = Agent.getSetting("lf.texturePack");
        if (name == null || name.trim().length() == 0) {
            return;
        }

        ClassPool parser = new ClassPool(true);
        String cp = System.getProperty("java.class.path");
        if (cp == null) {
            return;
        }
        ArrayList/*<String>*/ targets = new ArrayList/*<String>*/();
        String[] parts = cp.split(File.pathSeparator);
        for (int p = 0; p < parts.length; p++) {
            File f = new File(parts[p]);
            if (!f.isFile() || !f.getName().toLowerCase().endsWith(".jar")) {
                continue;
            }
            JarFile jar = null;
            try {
                jar = new JarFile(f);
                Enumeration en = jar.entries();
                while (en.hasMoreElements()) {
                    JarEntry e = (JarEntry) en.nextElement();
                    String nm = e.getName();
                    if (!nm.endsWith(".class") || nm.indexOf('$') >= 0) {
                        continue;
                    }
                    byte[] bytes;
                    try {
                        InputStream in = jar.getInputStream(e);
                        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) e.getSize());
                        byte[] buf = new byte[8192];
                        int r;
                        while ((r = in.read(buf)) > 0) {
                            bos.write(buf, 0, r);
                        }
                        in.close();
                        bytes = bos.toByteArray();
                    } catch (Throwable t) {
                        continue;
                    }
                    String fqcn = nm.substring(0, nm.length() - 6).replace('/', '.');
                    // agent/javassist/native-lib classes also carry
                    // getResourceAsStream sites - arming them would rewrite the
                    // pipeline's own resource reads; only game classes are targets
                    if (fqcn.startsWith("uk.betacraft.legacyfix.")
                        || fqcn.startsWith("javassist.")
                        || fqcn.startsWith("org.lwjgl.")
                        || fqcn.startsWith("com.google.")) {
                        continue;
                    }
                    try {
                        CtClass c = parser.makeClass(new ByteArrayInputStream(bytes));
                        ClassFile cf = c.getClassFile();
                        // native packs exist from a1.2.2 on - do not double up
                        if (fqcn.indexOf('.') >= 0
                            && fqcn.substring(fqcn.lastIndexOf('.') + 1).equals("TexturePackList")) {
                            Logger.info("[texturepack] TexturePackList present (native packs), staying inert.");
                            return;
                        }
                        if (hasResourceSites(cf.getConstPool())) {
                            targets.add(fqcn);
                        }
                    } catch (Throwable t) {
                        // unparseable; irrelevant
                    }
                }
            } catch (Throwable t) {
                // not a jar / locked; skip
            } finally {
                if (jar != null) {
                    try {
                        jar.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        if (targets.isEmpty()) {
            Logger.error("[texturepack] no getResourceAsStream-bearing class found - jar differs, staying inert.");
            return;
        }
        for (int i = 0; i < targets.size(); i++) {
            final String cls = (String) targets.get(i);
            pool.addCtTransformer(cls, new CtTransformer() {
                public void transform(CtClass cc) throws Exception {
                    rewrite(cc);
                }
            });
            Logger.info("[texturepack] armed loader class: " + cls);
        }
    }

    /** Constant-pool pre-scan: any getResourceAsStream(String)InputStream methodref on Class/ClassLoader. */
    private static boolean hasResourceSites(ConstPool cp) {
        for (int i = 1; i < cp.getSize(); i++) {
            if (cp.getTag(i) == ConstPool.CONST_Methodref
                && "getResourceAsStream".equals(cp.getMethodrefName(i))
                && RES_DESC.equals(cp.getMethodrefType(i))) {
                String owner = cp.getMethodrefClassName(i);
                if (isClass(owner) || isClassLoader(owner)) {
                    return true;
                }
            }
        }
        return false;
    }

    // ConstPool.getMethodrefClassName hands back dot names in this fork, but
    // accept both forms - a silent miss here is exactly the c0.25 skeleton bug.
    private static boolean isClass(String owner) {
        return "java.lang.Class".equals(owner) || "java/lang/Class".equals(owner);
    }

    private static boolean isClassLoader(String owner) {
        return "java.lang.ClassLoader".equals(owner) || "java/lang/ClassLoader".equals(owner);
    }

    /** In-place 182 -> 184 swap on every qualifying site; same 3 bytes, same stack. */
    private static void rewrite(CtClass cc) throws Exception {
        ClassFile cf = cc.getClassFile();
        ConstPool cp = cf.getConstPool();
        int store = cp.addClassInfo(STORE);
        int sref = cp.addMethodrefInfo(store, "lf$stream",
            "(Ljava/lang/Class;Ljava/lang/String;)Ljava/io/InputStream;");
        int lref = cp.addMethodrefInfo(store, "lf$streamLoader",
            "(Ljava/lang/ClassLoader;Ljava/lang/String;)Ljava/io/InputStream;");
        int n = 0;
        Iterator ms = cf.getMethods().iterator();
        while (ms.hasNext()) {
            CodeAttribute ca = ((MethodInfo) ms.next()).getCodeAttribute();
            if (ca == null) {
                continue;
            }
            CodeIterator ci = ca.iterator();
            while (ci.hasNext()) {
                int p = ci.next();
                if ((ci.byteAt(p) & 0xFF) != 182) { // invokevirtual
                    continue;
                }
                int idx = ci.u16bitAt(p + 1);
                if (cp.getTag(idx) != ConstPool.CONST_Methodref
                    || !"getResourceAsStream".equals(cp.getMethodrefName(idx))
                    || !RES_DESC.equals(cp.getMethodrefType(idx))) {
                    continue;
                }
                String owner = cp.getMethodrefClassName(idx);
                if (isClass(owner)) {
                    ci.writeByte(184, p); // invokestatic
                    ci.write16bit(sref, p + 1);
                    n++;
                } else if (isClassLoader(owner)) {
                    ci.writeByte(184, p);
                    ci.write16bit(lref, p + 1);
                    n++;
                }
            }
        }
        Logger.info("[texturepack] " + cc.getName() + ": " + n + " resource site(s) -> pack-first.");
    }
}
