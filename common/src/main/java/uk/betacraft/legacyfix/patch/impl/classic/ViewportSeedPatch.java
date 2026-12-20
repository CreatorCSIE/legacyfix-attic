package uk.betacraft.legacyfix.patch.impl.classic;

import javassist.CtClass;
import javassist.CtConstructor;
import javassist.CtField;
import javassist.bytecode.CodeAttribute;
import javassist.bytecode.CodeIterator;
import javassist.bytecode.ConstPool;
import javassist.bytecode.Opcode;
import uk.betacraft.legacyfix.Logger;
import uk.betacraft.legacyfix.patch.GameClasses;
import uk.betacraft.legacyfix.patch.api.CtTransformer;
import uk.betacraft.legacyfix.patch.api.Patch;
import uk.betacraft.legacyfix.patch.api.PatchException;
import uk.betacraft.legacyfix.patch.api.PatchPool;
import uk.betacraft.legacyfix.patch.api.PatchUnapplicableException;

/**
 * Seeds the game-side viewport fields with the real screen size at class-load time.
 * <p>
 * On Android (ZL2 rebase route) the applet is sized by the AWT stub before the
 * window goes fullscreen, so Minecraft's constructor stores a stale small
 * viewport (e.g. 640x480 / 854x480). The loading screen (Classic) and the
 * Mojang splash (Beta) render pre-main-loop with those values, producing a
 * small window in the corner for a few seconds. This patch overwrites the
 * width/height fields at the end of the Minecraft constructor with the real
 * screen size passed by the launcher via -Dglfwstub.windowWidth/windowHeight.
 * <p>
 * Orthogonal to classic-resize: seed = construction-time initial value
 * (pre-loop segment), resize = per-frame reconciliation in the main loop
 * (runtime drift). They coexist without ordering coupling.
 * <p>
 * Android-only: the platform gate (AWT stub fingerprint + glfwstub window
 * properties) is never satisfied on desktop, so desktop behaviour is unchanged.
 */
public class ViewportSeedPatch extends Patch {
    public static final String WIDTH_PROPERTY = "glfwstub.windowWidth";
    public static final String HEIGHT_PROPERTY = "glfwstub.windowHeight";

    public ViewportSeedPatch() {
        super("viewport-seed", "Seeds pre-loop viewport fields with the real screen size on Android", true);
    }

    private static boolean isAndroidFingerprint() {
        if (System.getenv("AWTSTUB_WIDTH") != null) {
            return true;
        }

        return System.getProperty("os.version", "").startsWith("Android-");
    }

    private static int getSeedWidth() {
        return Integer.getInteger(WIDTH_PROPERTY, 0);
    }

    private static int getSeedHeight() {
        return Integer.getInteger(HEIGHT_PROPERTY, 0);
    }

    @Override
    public boolean shouldApply(PatchPool patchPool) {
        if (!super.shouldApply(patchPool)) {
            return false;
        }

        if (!isAndroidFingerprint()) {
            return false;
        }

        return getSeedWidth() > 0 && getSeedHeight() > 0;
    }

    @Override
    public void apply(PatchPool patchPool) throws Exception {
        final int seedWidth = getSeedWidth();
        final int seedHeight = getSeedHeight();
        if (seedWidth <= 0 || seedHeight <= 0) {
            throw new PatchUnapplicableException("No glfwstub window size provided");
        }

        final String minecraftClassName = GameClasses.findMinecraftClass(patchPool);
        if (minecraftClassName == null) {
            throw new PatchException("No Minecraft class name found");
        }

        CtClass minecraftClass = patchPool.getRawClass(minecraftClassName);
        if (minecraftClass == null) {
            throw new PatchException("No Minecraft class found");
        }

        // Same probe as ClassicResizePatch: the width/height pair follows a
        // boolean in declaration order (boolean fullscreen-ish flag, int width, int height).
        CtField[] fields = minecraftClass.getDeclaredFields();
        CtField width = null;
        CtField height = null;
        for (int i = 0; i < fields.length - 2; i++) {
            if (fields[i].getType().equals(CtClass.booleanType)
                && fields[i + 1].getType().equals(CtClass.intType)
                && fields[i + 2].getType().equals(CtClass.intType)
            ) {
                width = fields[i + 1];
                height = fields[i + 2];
                break;
            }
        }

        if (width == null || height == null) {
            throw new PatchException("Game width / height fields were not found");
        }

        final String widthFieldName = width.getName();
        final String heightFieldName = height.getName();
        Logger.debug("Viewport seed target: " + minecraftClassName + "." + widthFieldName
            + " / " + heightFieldName + " = " + seedWidth + "x" + seedHeight);

        patchPool.addCtTransformer(minecraftClassName, new CtTransformer() {
            @Override
            public void transform(CtClass ctClass) throws Exception {
                if (ctClass.isFrozen()) {
                    ctClass.defrost();
                }

                for (CtConstructor ctor : ctClass.getDeclaredConstructors()) {
                    if (!assignsIntField(ctor, widthFieldName)) {
                        continue;
                    }

                    ctor.insertAfter("" +
                        "this." + widthFieldName + " = " + seedWidth + ";" +
                        "this." + heightFieldName + " = " + seedHeight + ";"
                    );
                    Logger.debug("Seeded viewport in " + ctClass.getName() + " constructor");
                }
            }
        });
    }

    private boolean assignsIntField(CtConstructor ctor, String fieldName) {
        try {
            CodeAttribute codeAttribute = ctor.getMethodInfo().getCodeAttribute();
            if (codeAttribute == null) {
                return false;
            }

            CodeIterator codeIterator = codeAttribute.iterator();
            ConstPool constPool = ctor.getMethodInfo().getConstPool();

            while (codeIterator.hasNext()) {
                int pos = codeIterator.next();
                if (codeIterator.byteAt(pos) != Opcode.PUTFIELD) {
                    continue;
                }

                int fieldIndex = codeIterator.u16bitAt(pos + 1);
                if (fieldName.equals(constPool.getFieldrefName(fieldIndex))
                    && "I".equals(constPool.getFieldrefType(fieldIndex))
                ) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }

        return false;
    }
}
